package io.github.ghiloufibg.muninn.server;

import io.github.ghiloufibg.muninn.persistence.SnapshotFile;
import io.github.ghiloufibg.muninn.protocol.RespLimits;
import io.github.ghiloufibg.muninn.protocol.command.CommandParser;
import io.github.ghiloufibg.muninn.store.Keyspace;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.time.InstantSource;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.random.RandomGenerator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class MuninnServer implements AutoCloseable {

  private static final Logger LOG = LoggerFactory.getLogger(MuninnServer.class);
  private static final int BACKLOG = 1024;

  private final ServerConfig config;
  private final RespLimits limits;
  private final CommandParser parser = new CommandParser();
  private final CommandEngine engine;
  private final ExecutionLoop loop = new ExecutionLoop();
  private final ExecutorService background =
      Executors.newSingleThreadExecutor(Thread.ofPlatform().name("muninn-background").factory());
  private final ServerSocket serverSocket;

  private MuninnServer(final ServerConfig config, final InstantSource clock) throws IOException {
    this.config = config;
    this.limits = RespLimits.withMaxBulk(config.maxBulkBytes());
    final Keyspace keyspace =
        new Keyspace(
            config.databases(),
            config.encodingLimits(),
            clock,
            RandomGenerator.of("Xoroshiro128PlusPlus"));
    final SnapshotFile snapshotFile = new SnapshotFile(config.snapshotPath());
    if (snapshotFile.exists()) {
      snapshotFile.load(keyspace);
      LOG.info("Loaded snapshot {}", config.snapshotPath());
    }
    final SnapshotManager snapshots =
        new SnapshotManager(keyspace, snapshotFile, config.savePoints(), background, loop::submit);
    this.engine = new CommandEngine(keyspace, config, snapshots, (_, _) -> {});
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

  public int port() {
    return serverSocket.getLocalPort();
  }

  /** Stops accepting clients, finishes queued commands and closes every connection. */
  @Override
  public void close() {
    try {
      serverSocket.close();
    } catch (final IOException failure) {
      LOG.warn("Could not close the server socket", failure);
    }
    loop.stop();
    background.close();
  }

  private void open() throws IOException {
    serverSocket.setReuseAddress(true);
    serverSocket.bind(new InetSocketAddress(config.bind(), config.port()), BACKLOG);
    loop.start(engine);
    Thread.ofVirtual().name("muninn-acceptor").start(this::acceptClients);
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
    socket.setTcpNoDelay(true);
    new ClientConnection(socket, parser, limits, loop, engine).start();
  }
}
