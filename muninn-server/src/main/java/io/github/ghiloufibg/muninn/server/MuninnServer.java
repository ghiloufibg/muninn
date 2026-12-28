package io.github.ghiloufibg.muninn.server;

import io.github.ghiloufibg.muninn.persistence.SnapshotFile;
import io.github.ghiloufibg.muninn.protocol.RespLimits;
import io.github.ghiloufibg.muninn.protocol.command.CommandParser;
import io.github.ghiloufibg.muninn.protocol.command.ReplicationCommand.Address;
import io.github.ghiloufibg.muninn.store.Keyspace;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.InstantSource;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.random.RandomGenerator;
import javax.net.ssl.SSLContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class MuninnServer implements AutoCloseable {

  private static final Logger LOG = LoggerFactory.getLogger(MuninnServer.class);
  private static final int BACKLOG = 1024;
  private static final Duration DRAIN_PATIENCE = Duration.ofSeconds(2);
  private static final byte[] TOO_MANY_CLIENTS =
      "-ERR max number of clients reached\r\n".getBytes(StandardCharsets.US_ASCII);

  private final ServerConfig config;
  private final RespLimits limits;
  private final Optional<SSLContext> tls;
  private final CommandParser parser = new CommandParser();
  private final CommandEngine engine;
  private final ExecutionLoop loop = new ExecutionLoop();
  private final ExecutorService background = daemonExecutor("muninn-background");
  // Separate, so that a long snapshot write cannot delay the sync that is due every second.
  private final ExecutorService syncing = daemonExecutor("muninn-sync");
  private final Set<ClientConnection> connections = ConcurrentHashMap.newKeySet();
  private final ServerSocket serverSocket;

  private MuninnServer(final ServerConfig config, final InstantSource clock) throws IOException {
    this.config = config;
    this.tls = Tls.load(config);
    this.limits = RespLimits.withMaxBulk(config.maxBulkBytes());
    final Keyspace keyspace =
        new Keyspace(
            config.databases(),
            config.encodingLimits(),
            clock,
            RandomGenerator.of("Xoroshiro128PlusPlus"));
    if (config.offHeapMinimumLength() > 0) {
      keyspace.storeOffHeap(config.offHeapMinimumLength());
    }
    final SnapshotFile snapshotFile = new SnapshotFile(config.snapshotPath());
    final StorageLoader loader = new StorageLoader(keyspace, parser);
    final MutationLog mutationLog;
    if (config.appendOnly()) {
      mutationLog = openLog(keyspace, loader, snapshotFile);
    } else {
      loader.loadSnapshot(snapshotFile);
      mutationLog = new DisabledMutationLog();
    }
    final SnapshotManager snapshots =
        new SnapshotManager(keyspace, snapshotFile, config.savePoints(), background, loop::submit);
    this.engine =
        new CommandEngine(
            keyspace,
            config,
            snapshots,
            mutationLog,
            loader.position(),
            new ServerLinks(),
            System::nanoTime);
    this.serverSocket = new ServerSocket();
  }

  public static MuninnServer start(final ServerConfig config) {
    return start(config, InstantSource.system());
  }

  static MuninnServer start(final ServerConfig config, final InstantSource clock) {
    try {
      final MuninnServer server = new MuninnServer(config, clock);
      server.open();
      return server;
    } catch (final IOException failure) {
      throw new UncheckedIOException(failure);
    }
  }

  private MutationLog openLog(
      final Keyspace keyspace, final StorageLoader loader, final SnapshotFile snapshotFile) {
    return new AofManager(
        keyspace,
        config.appendOnlyPath(),
        loader.openLog(config.appendOnlyPath(), snapshotFile),
        config,
        new AofManager.Executors(background, syncing, loop::submit));
  }

  private final class ServerLinks implements CommandEngine.Links {

    @Override
    public Replication.PrimaryLink openToPrimary(
        final Address primary, final Replication replication) {
      return ReplicaLink.open(
          primary,
          replication,
          new ReplicaLink.Environment(
              config.replication(), config.snapshotPath().getParent(), parser, loop::submit));
    }

    @Override
    public Failover.Link openToMember(final Address member) {
      return MemberLink.open(
          member, config.replication(), config.failover().orElseThrow().timeout());
    }

    @Override
    public void onExecutionThread(final Runnable task) {
      loop.submit(task);
    }
  }

  public int port() {
    return serverSocket.getLocalPort();
  }

  /** Stops accepting clients, finishes queued commands and closes every connection. */
  @Override
  public void close() {
    stopAccepting();
    loop.stop();
    releaseResources();
  }

  /**
   * Waits until a client or a disk failure stops the server. Returns false if it had to stop
   * because writes could no longer be made durable.
   */
  public boolean awaitStop() {
    loop.awaitStop();
    releaseResources();
    return !engine.hasFailed();
  }

  private void releaseResources() {
    final long deadline = System.nanoTime() + DRAIN_PATIENCE.toNanos();
    connections.forEach(
        connection -> connection.finish(Duration.ofNanos(deadline - System.nanoTime())));
    background.close();
    syncing.close();
  }

  private void stopAccepting() {
    try {
      serverSocket.close();
    } catch (final IOException failure) {
      LOG.warn("Could not close the server socket", failure);
    }
  }

  private static ExecutorService daemonExecutor(final String name) {
    return Executors.newSingleThreadExecutor(Thread.ofPlatform().daemon().name(name).factory());
  }

  private void open() throws IOException {
    serverSocket.setReuseAddress(true);
    serverSocket.bind(new InetSocketAddress(config.bind(), config.port()), BACKLOG);
    loop.start(engine, this::stopAccepting);
    Thread.ofVirtual().name("muninn-acceptor").start(this::acceptClients);
    if (config.password().isEmpty() && !serverSocket.getInetAddress().isLoopbackAddress()) {
      LOG.warn("Anyone who can reach this address has full access, as 'requirepass' is not set");
    }
    LOG.info("Listening on {}:{}", config.bind(), port());
  }

  private void acceptClients() {
    while (!serverSocket.isClosed()) {
      try {
        accept(serverSocket.accept());
      } catch (final IOException failure) {
        if (!serverSocket.isClosed()) {
          LOG.warn("Could not accept a client", failure);
        }
      }
    }
  }

  private void accept(final Socket socket) throws IOException {
    if (connections.size() >= config.maxClients()) {
      try (socket) {
        if (tls.isEmpty()) {
          socket.getOutputStream().write(TOO_MANY_CLIENTS);
        }
      }
      return;
    }
    socket.setTcpNoDelay(true);
    final Transport transport =
        tls.isPresent() ? Transport.encrypted(socket, tls.get()) : Transport.plain(socket);
    final ClientConnection connection =
        new ClientConnection(
            transport,
            parser,
            limits,
            new ClientConnection.OutputLimits(
                config.maxPushBytes(), config.replication().maxOutputBytes()),
            loop,
            engine);
    connections.add(connection);
    connection.start(() -> connections.remove(connection));
    if (serverSocket.isClosed()) {
      connection.finish(Duration.ZERO);
    }
  }
}
