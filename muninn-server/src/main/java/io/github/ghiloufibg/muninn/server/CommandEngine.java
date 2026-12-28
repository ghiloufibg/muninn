package io.github.ghiloufibg.muninn.server;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.core.exception.MuninnCommandException;
import io.github.ghiloufibg.muninn.core.exception.MuninnPersistenceException;
import io.github.ghiloufibg.muninn.persistence.ReplicationPosition;
import io.github.ghiloufibg.muninn.protocol.ProtocolVersion;
import io.github.ghiloufibg.muninn.protocol.Resp;
import io.github.ghiloufibg.muninn.protocol.command.Command;
import io.github.ghiloufibg.muninn.protocol.command.ConnectionCommand;
import io.github.ghiloufibg.muninn.protocol.command.ListCommand;
import io.github.ghiloufibg.muninn.protocol.command.MayBlock;
import io.github.ghiloufibg.muninn.protocol.command.ReplicationCommand;
import io.github.ghiloufibg.muninn.protocol.command.ReplicationCommand.Address;
import io.github.ghiloufibg.muninn.protocol.command.ServerCommand;
import io.github.ghiloufibg.muninn.protocol.command.StreamCommand;
import io.github.ghiloufibg.muninn.protocol.command.SubscriptionCommand;
import io.github.ghiloufibg.muninn.protocol.command.TransactionCommand;
import io.github.ghiloufibg.muninn.store.ChangeListener;
import io.github.ghiloufibg.muninn.store.Db;
import io.github.ghiloufibg.muninn.store.Evictor;
import io.github.ghiloufibg.muninn.store.ExpiryCycle;
import io.github.ghiloufibg.muninn.store.Keyspace;
import io.github.ghiloufibg.muninn.store.RList;
import io.github.ghiloufibg.muninn.store.RStream;
import io.github.ghiloufibg.muninn.store.RedisValue;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Queue;
import java.util.Set;
import java.util.function.LongSupplier;
import java.util.stream.LongStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Applies client requests to the keyspace. Every method runs on the execution thread. */
final class CommandEngine {

  private static final Logger LOG = LoggerFactory.getLogger(CommandEngine.class);

  private static final Resp ROLE_CHANGED =
      Resp.error(
          "UNBLOCKED",
          "force unblock from blocking operation, instance state changed (master -> replica?)");
  private static final Resp UNBLOCKED =
      Resp.error("UNBLOCKED", "client unblocked via CLIENT UNBLOCK");
  private static final Duration EXPIRY_BUDGET = Duration.ofMillis(5);

  /** A parsed command along with the arguments it was parsed from. */
  record Request(Command command, List<Bytes> arguments) {}

  /** How to reach other servers. */
  interface Links {

    Replication.PrimaryLink openToPrimary(Address primary, Replication replication);

    Failover.Link openToMember(Address member);

    /** Runs what comes back from them. */
    void onExecutionThread(Runnable task);
  }

  private final Keyspace keyspace;
  private final CommandExecutor executor;
  private final Transactions transactions;
  private final Credentials credentials;
  private final KeyspaceNotifier notifier;
  private final ReplicationFeed feed;
  private final Replication replication;
  private final Optional<Failover> failover;
  private final SlowLog slowLog;
  private final ConfigRegistry registry;
  private final PubSub pubSub = new PubSub(this::push);
  private final BlockedClients blocked = new BlockedClients();
  private final ReplicaWaiters replicaWaiters = new ReplicaWaiters();
  private final ClientPause pause = new ClientPause();
  private final Queue<Session> resumable = new ArrayDeque<>();
  private final LongSupplier nanoTime;
  private final MutationLog mutationLog;
  private final ExpiryCycle expiryCycle;
  private final SnapshotManager snapshots;
  private final Evictor evictor;
  private final long startedAt;
  private final Set<Session> sessions = new LinkedHashSet<>();
  private final List<Runnable> deliveries = new ArrayList<>();
  private boolean failed;
  private boolean shuttingDown;
  private long processedCommands;

  CommandEngine(
      final Keyspace keyspace,
      final ServerConfig config,
      final SnapshotManager snapshots,
      final MutationLog mutationLog,
      final Optional<ReplicationPosition> restored,
      final Links links,
      final LongSupplier nanoTime) {
    this.nanoTime = nanoTime;
    this.credentials = new Credentials(config.password());
    this.snapshots = snapshots;
    this.keyspace = keyspace;
    this.mutationLog = mutationLog;
    this.expiryCycle = new ExpiryCycle(keyspace, System::nanoTime);
    this.evictor = new Evictor(keyspace);
    evictor.setMaxBytes(config.maxMemory());
    evictor.setPolicy(config.evictionPolicy());
    this.notifier = new KeyspaceNotifier(pubSub, config.notifiedEvents());
    this.feed = new ReplicationFeed(keyspace, config.replication(), nanoTime, deliveries::add);
    this.slowLog = new SlowLog(config.slowLogMinimumMicros(), config.slowLogMaxEntries());
    this.registry = adjustableConfig(config);
    this.startedAt = keyspace.clock().millis();
    final Propagation propagation = new Propagation();
    final ServerCommands serverCommands =
        new ServerCommands(
            keyspace, describeServer(), registry, snapshots, mutationLog, pubSub, slowLog);
    this.executor =
        new CommandExecutor(
            keyspace,
            new CommandDispatcher(
                serverCommands,
                new ClientCommands(new Clients(), keyspace.clock()),
                keyspace,
                propagation),
            propagation,
            mutationLog,
            evictor,
            notifier,
            feed,
            slowLog,
            nanoTime);
    this.replication = new Replication(keyspace, executor, mutationLog, feed, links::openToPrimary);
    this.transactions = new Transactions(keyspace, executor);
    keyspace.onChange(this::onChange);
    restored.ifPresent(feed::continueFrom);
    mutationLog.recordPositionsFrom(feed::position);
    snapshots.recordPositionsFrom(feed::position);
    config.replication().primary().ifPresent(replication::follow);
    this.failover =
        config
            .failover()
            .map(
                settings ->
                    new Failover(
                        settings,
                        new ElectedRole(),
                        links::openToMember,
                        links::onExecutionThread,
                        keyspace.random(),
                        nanoTime));
    failover.ifPresent(
        manager -> {
          replication.manageBy(manager);
          executor.requireQuorum(manager::mayWrite);
        });
    if (!replication.isReplica()) {
      feed.startWriting();
    }
  }

  private final class ElectedRole implements Failover.Role {

    @Override
    public boolean hasData() {
      return keyspace.databases().stream().anyMatch(db -> db.size() > 0);
    }

    @Override
    public long feedOffset() {
      return feed.offset();
    }

    @Override
    public long linkOffset() {
      return replication.linkOffset();
    }

    @Override
    public void becomePrimary() {
      changeRole(Optional.empty());
    }

    @Override
    public void follow(final Address primary) {
      replication.followElected(primary);
      recordPrimary(Optional.of(primary));
      releaseWaiting();
    }

    @Override
    public void awaitPrimary() {
      replication.awaitPrimary();
      recordPrimary(Optional.empty());
      releaseWaiting();
    }
  }

  private final class Clients implements ClientCommands.Host {

    @Override
    public Collection<Session> sessions() {
      return Collections.unmodifiableSet(sessions);
    }

    @Override
    public boolean isReplica(final Session session) {
      return feed.isReplica(session);
    }

    @Override
    public boolean isBlocked(final Session session) {
      return blocked.isBlocked(session) || replicaWaiters.isWaiting(session);
    }

    @Override
    public boolean unblock(final Session session, final boolean withError) {
      final Optional<Resp> timedOut =
          blocked.isBlocked(session)
              ? Optional.of(Resp.NullReply.ARRAY)
              : replicaWaiters.offsetOf(session).stream()
                  .mapToObj(offset -> Resp.integer(feed.countAcknowledged(offset)))
                  .findFirst();
      timedOut.ifPresent(reply -> release(session, withError ? UNBLOCKED : reply));
      return timedOut.isPresent();
    }

    @Override
    public void kill(final Session session) {
      disconnect(session);
      deliveries.add(session.replies()::closeNow);
    }

    @Override
    public void pause(final Duration duration, final boolean onlyWrites) {
      pause.begin(nanoTime.getAsLong() + duration.toNanos(), onlyWrites);
    }

    @Override
    public void unpause() {
      pause.end();
    }
  }

  private void onChange(final int database, final Bytes key, final ChangeListener.Change change) {
    executor.onChange(database, key, change);
    switch (change) {
      case WRITTEN, RENAMED_TO -> blocked.markReady(database, key);
      default -> {
        // Only new data can let a blocked client continue.
      }
    }
    notifier.onChange(database, key, change);
  }

  void connect(final Session session) {
    sessions.add(session);
    session.connected(keyspace.clock().millis());
    if (!credentials.areRequired()) {
      session.markAuthenticated();
    }
  }

  void disconnect(final Session session) {
    sessions.remove(session);
    pubSub.removeAll(session);
    feed.detach(session);
    blocked.unblock(session);
    replicaWaiters.remove(session);
    pause.forget(session);
    session.deferredRequests().clear();
    session.markClosing();
    deliveries.add(session.replies()::closeAfterReplies);
  }

  void handle(final Session session, final Request request) {
    inTurn(session, () -> process(session, request));
  }

  /** Answers a request that did not parse, in order with the replies before it. */
  void reject(final Session session, final MuninnCommandException error) {
    inTurn(
        session,
        () -> {
          if (session.isInTransaction()) {
            session.transaction().markBroken();
          }
          reply(session, CommandExecutor.toReply(error));
        });
  }

  void rejectProtocol(final Session session, final String message) {
    inTurn(
        session,
        () -> {
          reply(session, Resp.error("ERR", "Protocol error: " + message));
          disconnect(session);
        });
  }

  /** Answers blocked clients whose timeout has passed. */
  void releaseTimedOut() {
    final long now = nanoTime.getAsLong();
    if (pause.endIfOver(now)) {
      keyspace.atOneInstant(this::settle);
    }
    Optional<BlockedClients.Waiter> waiter = blocked.nextTimedOut(now);
    while (waiter.isPresent()) {
      release(waiter.get().session(), Resp.NullReply.ARRAY);
      keyspace.atOneInstant(this::settle);
      waiter = blocked.nextTimedOut(now);
    }
    for (final ReplicaWaiters.Waiter overdue : replicaWaiters.timedOut(now)) {
      release(overdue.session(), Resp.integer(feed.countAcknowledged(overdue.offset())));
      keyspace.atOneInstant(this::settle);
    }
  }

  /** The nano time at which {@link #releaseTimedOut} next has something to do. */
  OptionalLong nextDeadline() {
    return LongStream.concat(
            blocked.nextDeadline().stream(),
            LongStream.concat(
                replicaWaiters.nextDeadline().stream(), pause.nextDeadline().stream()))
        .reduce((left, right) -> left - right <= 0 ? left : right);
  }

  /** Replies are released only here, so that later durability work can run before them. */
  void endBatch() {
    feed.flush();
    try {
      mutationLog.flush();
    } catch (final MuninnPersistenceException failure) {
      LOG.error("Stopping, because acknowledged writes could no longer be made durable", failure);
      failed = true;
      deliveries.clear();
      List.copyOf(sessions).forEach(this::disconnect);
    }
    deliveries.forEach(Runnable::run);
    deliveries.clear();
  }

  /** True once the engine cannot keep its promises any more and the server has to stop. */
  boolean hasFailed() {
    return failed;
  }

  boolean isShuttingDown() {
    return shuttingDown;
  }

  /** Periodic work, run between commands. */
  void tick() {
    expiryCycle.run(EXPIRY_BUDGET);
    snapshots.tick();
    feed.tick();
    mutationLog.tick();
    failover.ifPresent(Failover::tick);
    endBatch();
  }

  void close() {
    replication.close();
    failover.ifPresent(Failover::close);
    List.copyOf(sessions).forEach(this::disconnect);
    endBatch();
    mutationLog.close();
    if (!shuttingDown) {
      saveOnClose();
    }
    keyspace.close();
  }

  private void saveOnClose() {
    try {
      snapshots.saveBeforeShutdown(ServerCommand.SaveMode.IF_CONFIGURED);
    } catch (final MuninnPersistenceException failure) {
      LOG.error("Could not save on shutdown", failure);
    }
  }

  /** Runs a client's task now, or once the client is no longer blocked. */
  private void inTurn(final Session session, final Runnable task) {
    if (session.isClosing() || shuttingDown) {
      return;
    }
    if (isWaiting(session)) {
      session.deferredRequests().add(task);
      return;
    }
    keyspace.atOneInstant(
        () -> {
          task.run();
          settle();
        });
  }

  /** Lets every client continue that the last command unblocked, directly or indirectly. */
  private void settle() {
    while (true) {
      executor.holdRemovals(pause.isActive());
      final Optional<BlockedClients.DbKey> key = blocked.nextReadyKey();
      if (key.isPresent()) {
        serve(key.get());
      } else if (pause.hasReleased()) {
        final Map.Entry<Session, Request> released = pause.nextReleased();
        process(released.getKey(), released.getValue());
        resumable.add(released.getKey());
      } else if (!resumable.isEmpty()) {
        resume(resumable.remove());
      } else {
        return;
      }
    }
  }

  private MayBlock startingNow(final Session session, final MayBlock command) {
    return command instanceof StreamCommand.Read read
        ? StreamCommands.startingNow(keyspace.db(session.database()), read)
        : command;
  }

  private void serve(final BlockedClients.DbKey key) {
    final Optional<RedisValue> value = keyspace.db(key.database()).find(key.key());
    if (value.isEmpty()) {
      return;
    }
    switch (value.get()) {
      case RList _ -> serveList(key);
      case RStream _ -> serveStream(key);
      default -> {
        // Nobody waits for the other types.
      }
    }
  }

  /** Reading takes nothing away, so everyone gets a turn. */
  private void serveStream(final BlockedClients.DbKey key) {
    for (final BlockedClients.Waiter waiter :
        blocked.allWaiting(key, StreamCommand.Reading.class)) {
      final Command command = (StreamCommand.Reading) waiter.command();
      final Resp reply = executor.execute(waiter.session(), new Request(command, List.of()));
      if (!(reply instanceof Resp.NullReply)) {
        release(waiter.session(), reply);
      }
    }
  }

  private void serveList(final BlockedClients.DbKey key) {
    Optional<BlockedClients.Waiter> waiter =
        blocked.longestWaiting(key, ListCommand.Blocking.class);
    while (waiter.isPresent() && holdsList(key)) {
      final ListCommand.Blocking command =
          switch ((ListCommand.Blocking) waiter.get().command()) {
            case ListCommand.BlockingPop pop ->
                new ListCommand.BlockingPop(List.of(key.key()), pop.end(), pop.timeout());
            case ListCommand.BlockingMove move -> move;
          };
      final Resp reply = executor.execute(waiter.get().session(), new Request(command, List.of()));
      if (reply instanceof Resp.NullReply) {
        return;
      }
      release(waiter.get().session(), reply);
      waiter = blocked.longestWaiting(key, ListCommand.Blocking.class);
    }
  }

  private boolean holdsList(final BlockedClients.DbKey key) {
    return keyspace.db(key.database()).find(key.key()).filter(RList.class::isInstance).isPresent();
  }

  private boolean isWaiting(final Session session) {
    return blocked.isBlocked(session)
        || replicaWaiters.isWaiting(session)
        || pause.isHolding(session);
  }

  private void release(final Session session, final Resp reply) {
    blocked.unblock(session);
    replicaWaiters.remove(session);
    reply(session, reply);
    resumable.add(session);
  }

  /** Runs one deferred request, so that whatever it unblocks is served before the next. */
  private void resume(final Session session) {
    if (session.isClosing() || isWaiting(session)) {
      return;
    }
    final Runnable next = session.deferredRequests().poll();
    if (next != null) {
      next.run();
      resumable.add(session);
    }
  }

  private void process(final Session session, final Request request) {
    if (feed.isReplica(session)) {
      handleReplica(session, request.command());
      return;
    }
    if (pause.appliesTo(session, request.command())) {
      pause.hold(session, request);
      return;
    }
    processedCommands++;
    session.requested(request.arguments(), keyspace.clock().millis());
    if (request.command() instanceof ConnectionCommand.Authenticate attempt
        && !session.isInTransaction()) {
      reply(session, CommandExecutor.orError(() -> authenticate(session, attempt)));
    } else if (request.command() instanceof ConnectionCommand.Hello hello
        && !session.isInTransaction()) {
      reply(session, CommandExecutor.orError(() -> greet(session, hello)));
    } else if (!session.isAuthenticated()
        && !(request.command() instanceof ConnectionCommand.Quit)) {
      reply(session, Resp.error("NOAUTH", "Authentication required."));
    } else if (isLimitedToSubscriptions(session) && !isAllowedWhileSubscribed(request.command())) {
      reply(session, Resp.error("ERR", refusalWhileSubscribed(request)));
    } else if (request.command() instanceof SubscriptionCommand command
        && !session.isInTransaction()) {
      final List<Resp> confirmations = pubSub.execute(session, command);
      confirmations.subList(0, confirmations.size() - 1).forEach(each -> push(session, each));
      // Sent even with replies turned off, as subscribers could not do without.
      session.takesNextReply();
      deliveries.add(() -> session.replies().reply(confirmations.getLast()));
    } else if (request.command() instanceof ReplicationCommand command
        && !session.isInTransaction()) {
      executeReplication(session, command);
    } else {
      final boolean mayBlock = !session.isInTransaction();
      final Resp reply = execute(session, request);
      if (mayBlock
          && reply instanceof Resp.NullReply
          && request.command() instanceof MayBlock command
          && command.waits()) {
        blocked.block(session, startingNow(session, command), nanoTime.getAsLong());
      } else if (request.command() instanceof ServerCommand.Shutdown && reply == Resp.OK) {
        // As in Redis, success shows only by the connection closing.
        shuttingDown = true;
      } else {
        reply(session, reply);
      }
    }
    if (request.command() instanceof ConnectionCommand.Quit
        || session.isClosingAfterThisRequest()) {
      disconnect(session);
    }
  }

  /** From a replica nothing else is expected, and a reply would garble the stream it receives. */
  private void handleReplica(final Session session, final Command command) {
    session.replies().skipReply();
    if (command instanceof ReplicationCommand.Acknowledge progress) {
      feed.acknowledge(session, progress.offset());
      for (final ReplicaWaiters.Waiter waiter : replicaWaiters.all()) {
        final int acknowledged = feed.countAcknowledged(waiter.offset());
        if (acknowledged >= waiter.replicas()) {
          release(waiter.session(), Resp.integer(acknowledged));
        }
      }
    } else {
      disconnect(session);
    }
  }

  private void executeReplication(final Session session, final ReplicationCommand command) {
    try {
      switch (command) {
        case ReplicationCommand.Synchronize request -> replication.attach(session, request);
        case ReplicationCommand.ReplicaOf change -> {
          if (failover.isPresent()) {
            throw new MuninnCommandException(
                "REPLICAOF cannot be used, as the failover group elects its primary");
          }
          reply(session, changeRole(change.primary()));
        }
        case ReplicationCommand.Wait wait -> waitForReplicas(session, wait);
        case ReplicationCommand.MemberMessage message ->
            reply(
                session,
                failover
                    .orElseThrow(
                        () -> new MuninnCommandException("this server is in no failover group"))
                    .receive(message));
        case ReplicationCommand.Acknowledge _ ->
            throw new MuninnCommandException("only replicas may acknowledge");
      }
    } catch (final MuninnCommandException error) {
      reply(session, CommandExecutor.toReply(error));
    }
  }

  private void waitForReplicas(final Session session, final ReplicationCommand.Wait command) {
    if (replication.isReplica()) {
      throw new MuninnCommandException("WAIT cannot be used with replica instances.");
    }
    final long offset = feed.offset();
    final int acknowledged = feed.countAcknowledged(offset);
    if (acknowledged >= command.replicas()) {
      reply(session, Resp.integer(acknowledged));
      return;
    }
    replicaWaiters.add(
        session, offset, command.replicas(), command.timeout(), nanoTime.getAsLong());
    feed.requestAcknowledgements();
  }

  private Resp changeRole(final Optional<Address> primary) {
    final Resp reply = primary.map(replication::follow).orElseGet(replication::promote);
    recordPrimary(primary);
    if (primary.isPresent()) {
      releaseWaiting();
    }
    return reply;
  }

  private void recordPrimary(final Optional<Address> primary) {
    registry.record(
        "replicaof", primary.map(address -> address.host() + " " + address.port()).orElse(""));
  }

  /** These clients wait for something that only happens on a primary. */
  private void releaseWaiting() {
    blocked.sessions().forEach(waiting -> release(waiting, ROLE_CHANGED));
    replicaWaiters.all().forEach(waiter -> release(waiter.session(), ROLE_CHANGED));
  }

  Replication replication() {
    return replication;
  }

  private Resp authenticate(final Session session, final ConnectionCommand.Authenticate attempt) {
    credentials.verify(attempt);
    session.markAuthenticated();
    return Resp.OK;
  }

  private Resp greet(final Session session, final ConnectionCommand.Hello hello) {
    hello.credentials().ifPresent(attempt -> authenticate(session, attempt));
    if (!session.isAuthenticated()) {
      throw new MuninnCommandException(
          "NOAUTH", "HELLO needs the AUTH option, as this server requires a password");
    }
    hello.clientName().ifPresent(session::rename);
    hello
        .version()
        .ifPresent(
            version -> {
              session.useProtocol(version);
              deliveries.add(() -> session.replies().useProtocol(version));
            });
    return new Resp.MapReply(
        List.of(
            Resp.bulk("server"),
            Resp.bulk("muninn"),
            Resp.bulk("version"),
            Resp.bulk(ServerInfo.VERSION),
            Resp.bulk("proto"),
            Resp.integer(session.protocol() == ProtocolVersion.RESP3 ? 3 : 2),
            Resp.bulk("id"),
            Resp.integer(session.id()),
            Resp.bulk("mode"),
            Resp.bulk("standalone"),
            Resp.bulk("role"),
            Resp.bulk(replication.isReplica() ? "replica" : "master"),
            Resp.bulk("modules"),
            Resp.array()));
  }

  /** RESP3 marks published messages, so its clients can tell them from the replies to commands. */
  private static boolean isLimitedToSubscriptions(final Session session) {
    return session.protocol() == ProtocolVersion.RESP2 && session.subscriptionCount() > 0;
  }

  private static boolean isAllowedWhileSubscribed(final Command command) {
    return command instanceof SubscriptionCommand
        || command instanceof ConnectionCommand.Ping
        || command instanceof ConnectionCommand.Quit;
  }

  private static String refusalWhileSubscribed(final Request request) {
    return "Can't execute '"
        + request.arguments().getFirst().toString().toLowerCase(Locale.ROOT)
        + "': only (P)SUBSCRIBE / (P)UNSUBSCRIBE / PING / QUIT are allowed in this context";
  }

  private Resp execute(final Session session, final Request request) {
    if (request.command() instanceof TransactionCommand command) {
      return CommandExecutor.orError(() -> transactions.execute(session, command));
    }
    if (session.isInTransaction() && !(request.command() instanceof ConnectionCommand.Quit)) {
      return CommandExecutor.orError(() -> transactions.queue(session, request));
    }
    if (isLimitedToSubscriptions(session)
        && request.command() instanceof ConnectionCommand.Ping ping) {
      return Resp.array(Resp.bulk("pong"), Resp.bulk(ping.message().orElse(Bytes.of(""))));
    }
    return executor.execute(session, request);
  }

  private void push(final Session session, final Resp message) {
    deliveries.add(() -> session.replies().push(message));
  }

  private void reply(final Session session, final Resp reply) {
    deliveries.add(
        session.takesNextReply()
            ? () -> session.replies().reply(reply)
            : session.replies()::skipReply);
  }

  private ConfigRegistry adjustableConfig(final ServerConfig config) {
    final ConfigRegistry adjustable = new ConfigRegistry(config.settings());
    adjustable.allowUpdates(
        "maxmemory", value -> evictor.setMaxBytes(ServerConfig.parseMemory(value)));
    adjustable.allowUpdates(
        "maxmemory-policy", value -> evictor.setPolicy(ServerConfig.parsePolicy(value)));
    adjustable.allowUpdates("notify-keyspace-events", notifier::configure);
    adjustable.allowUpdates(
        ServerConfig.SLOW_LOG_THRESHOLD,
        value -> slowLog.setMinimumMicros(ServerConfig.parseSlowLogThreshold(value)));
    adjustable.allowUpdates(
        ServerConfig.SLOW_LOG_SIZE,
        value -> slowLog.setMaxEntries(ServerConfig.parseSlowLogSize(value)));
    adjustable.allowUpdates("requirepass", credentials::change);
    if (mutationLog instanceof AofManager aof) {
      adjustable.allowUpdates(
          "appendfsync", value -> aof.setPolicy(ServerConfig.parseFsync(value)));
    }
    return adjustable;
  }

  private ServerInfo describeServer() {
    final ServerInfo info = new ServerInfo();
    info.addSection(
        "server",
        () ->
            fields(
                "muninn_version",
                ServerInfo.VERSION,
                "java_version",
                Runtime.version(),
                "process_id",
                ProcessHandle.current().pid(),
                "uptime_in_seconds",
                (keyspace.clock().millis() - startedAt) / 1000));
    info.addSection(
        "clients",
        () ->
            fields(
                "connected_clients", sessions.size(),
                "blocked_clients", blocked.size() + replicaWaiters.size(),
                "pubsub_channels", pubSub.count(SubscriptionCommand.Kind.CHANNEL),
                "pubsub_patterns", pubSub.count(SubscriptionCommand.Kind.PATTERN)));
    info.addSection(
        "memory",
        () ->
            fields(
                "used_memory", keyspace.usedBytes(),
                "off_heap_used", keyspace.offHeapUsedBytes(),
                "off_heap_reserved", keyspace.offHeapReservedBytes(),
                "maxmemory", evictor.maxBytes(),
                "maxmemory_policy", evictor.policy().displayName()));
    info.addSection(
        "stats",
        () ->
            fields(
                "total_commands_processed", processedCommands,
                "expired_keys", executor.expiredKeys(),
                "evicted_keys", executor.evictedKeys()));
    info.addSection(
        "persistence",
        () -> {
          final Map<String, Object> fields = snapshots.describe();
          fields.putAll(mutationLog.describe());
          return fields;
        });
    info.addSection("replication", () -> replication.describe());
    info.addSection("keyspace", this::describeKeyspace);
    return info;
  }

  private Map<String, Object> describeKeyspace() {
    final Map<String, Object> fields = new LinkedHashMap<>();
    for (final Db db : keyspace.databases()) {
      if (db.size() > 0) {
        fields.put("db" + db.index(), "keys=" + db.size() + ",expires=" + db.expiryCount());
      }
    }
    return fields;
  }

  private static Map<String, Object> fields(final Object... namesAndValues) {
    final Map<String, Object> fields = new LinkedHashMap<>();
    for (int i = 0; i < namesAndValues.length; i += 2) {
      fields.put((String) namesAndValues[i], namesAndValues[i + 1]);
    }
    return fields;
  }
}
