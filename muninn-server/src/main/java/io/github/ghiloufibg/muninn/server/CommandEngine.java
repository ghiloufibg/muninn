package io.github.ghiloufibg.muninn.server;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.core.exception.MuninnCommandException;
import io.github.ghiloufibg.muninn.core.exception.MuninnPersistenceException;
import io.github.ghiloufibg.muninn.core.exception.MuninnTypeException;
import io.github.ghiloufibg.muninn.protocol.Resp;
import io.github.ghiloufibg.muninn.protocol.command.Command;
import io.github.ghiloufibg.muninn.protocol.command.ConnectionCommand;
import io.github.ghiloufibg.muninn.protocol.command.GrowsMemory;
import io.github.ghiloufibg.muninn.store.Db;
import io.github.ghiloufibg.muninn.store.Evictor;
import io.github.ghiloufibg.muninn.store.ExpiryCycle;
import io.github.ghiloufibg.muninn.store.Keyspace;
import io.github.ghiloufibg.muninn.store.RemovalListener;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Applies client requests to the keyspace. Every method runs on the execution thread. */
final class CommandEngine {

  private static final Logger LOG = LoggerFactory.getLogger(CommandEngine.class);

  private static final Duration EXPIRY_BUDGET = Duration.ofMillis(5);
  private static final Bytes DEL = Bytes.of("DEL");

  /** A parsed command along with the arguments it was parsed from. */
  record Request(Command command, List<Bytes> arguments) {}

  private final Keyspace keyspace;
  private final CommandDispatcher dispatcher;
  private final Propagation propagation = new Propagation();
  private final MutationLog mutationLog;
  private final ExpiryCycle expiryCycle;
  private final SnapshotManager snapshots;
  private final Evictor evictor;
  private final long startedAt;
  private final Set<Session> sessions = new LinkedHashSet<>();
  private final List<Runnable> deliveries = new ArrayList<>();
  private long processedCommands;
  private long expiredKeys;
  private long evictedKeys;

  CommandEngine(
      final Keyspace keyspace,
      final ServerConfig config,
      final SnapshotManager snapshots,
      final MutationLog mutationLog) {
    this.snapshots = snapshots;
    this.keyspace = keyspace;
    this.mutationLog = mutationLog;
    this.expiryCycle = new ExpiryCycle(keyspace, System::nanoTime);
    this.evictor = new Evictor(keyspace);
    evictor.setMaxBytes(config.maxMemory());
    evictor.setPolicy(config.evictionPolicy());
    this.startedAt = keyspace.clock().millis();
    this.dispatcher =
        new CommandDispatcher(
            new ServerCommands(keyspace, describeServer(), adjustableConfig(config), snapshots),
            keyspace,
            propagation);
    keyspace.onRemoval(this::logRemoval);
  }

  void connect(final Session session) {
    sessions.add(session);
  }

  void disconnect(final Session session) {
    sessions.remove(session);
    session.markClosing();
    deliveries.add(session.replies()::closeAfterReplies);
  }

  void handle(final Session session, final Request request) {
    if (session.isClosing()) {
      return;
    }
    processedCommands++;
    reply(session, executeAndLog(session, request));
    if (request.command() instanceof ConnectionCommand.Quit) {
      disconnect(session);
    }
  }

  /** Answers a request that did not parse, in order with the replies before it. */
  void reject(final Session session, final MuninnCommandException error) {
    if (!session.isClosing()) {
      reply(session, toReply(error));
    }
  }

  void rejectProtocol(final Session session, final String message) {
    if (!session.isClosing()) {
      reply(session, Resp.error("ERR", "Protocol error: " + message));
      disconnect(session);
    }
  }

  /** Replies are released only here, so that later durability work can run before them. */
  void endBatch() {
    deliveries.forEach(Runnable::run);
    deliveries.clear();
  }

  /** Periodic work, run between commands. */
  void tick() {
    expiryCycle.run(EXPIRY_BUDGET);
    snapshots.tick();
    endBatch();
  }

  void close() {
    List.copyOf(sessions).forEach(this::disconnect);
    endBatch();
    snapshots.saveOnShutdown();
  }

  private Resp executeAndLog(final Session session, final Request request) {
    final long mutationsBefore = keyspace.mutations();
    final int database = session.database();
    final Resp reply = execute(session, request);
    final List<Bytes> logged = propagation.take(request.arguments());
    if (keyspace.mutations() != mutationsBefore) {
      mutationLog.append(database, logged);
    }
    return reply;
  }

  private void logRemoval(
      final int database, final Bytes key, final RemovalListener.Reason reason) {
    switch (reason) {
      case EXPIRED -> expiredKeys++;
      case EVICTED -> evictedKeys++;
    }
    mutationLog.append(database, List.of(DEL, key));
  }

  private Resp execute(final Session session, final Request request) {
    try {
      if (!evictor.makeRoom() && request.command() instanceof GrowsMemory) {
        throw new MuninnCommandException(
            "OOM", "command not allowed when used memory > 'maxmemory'.");
      }
      return dispatcher.dispatch(session, request.command());
    } catch (final MuninnCommandException error) {
      return toReply(error);
    } catch (final MuninnTypeException error) {
      return Resp.error("WRONGTYPE", error.getMessage());
    } catch (final MuninnPersistenceException error) {
      return Resp.error("ERR", error.getMessage());
    } catch (final RuntimeException failure) {
      LOG.error("Command failed unexpectedly", failure);
      return Resp.error("ERR", "internal error");
    }
  }

  private void reply(final Session session, final Resp reply) {
    deliveries.add(() -> session.replies().reply(reply));
  }

  private ConfigRegistry adjustableConfig(final ServerConfig config) {
    final ConfigRegistry registry = new ConfigRegistry(config.settings());
    registry.allowUpdates(
        "maxmemory", value -> evictor.setMaxBytes(ServerConfig.parseMemory(value)));
    registry.allowUpdates(
        "maxmemory-policy", value -> evictor.setPolicy(ServerConfig.parsePolicy(value)));
    return registry;
  }

  private ServerInfo describeServer() {
    final ServerInfo info = new ServerInfo();
    info.addSection(
        "server",
        () ->
            fields(
                "java_version", Runtime.version(),
                "process_id", ProcessHandle.current().pid(),
                "uptime_in_seconds", (keyspace.clock().millis() - startedAt) / 1000));
    info.addSection("clients", () -> fields("connected_clients", sessions.size()));
    info.addSection(
        "memory",
        () ->
            fields(
                "used_memory", keyspace.usedBytes(),
                "maxmemory", evictor.maxBytes(),
                "maxmemory_policy", evictor.policy().displayName()));
    info.addSection(
        "stats",
        () ->
            fields(
                "total_commands_processed", processedCommands,
                "expired_keys", expiredKeys,
                "evicted_keys", evictedKeys));
    info.addSection("persistence", snapshots::describe);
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

  private static Resp toReply(final MuninnCommandException error) {
    return Resp.error(error.code(), error.getMessage());
  }
}
