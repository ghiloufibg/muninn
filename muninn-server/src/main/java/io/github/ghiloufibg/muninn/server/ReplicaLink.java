package io.github.ghiloufibg.muninn.server;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.core.TlsClient;
import io.github.ghiloufibg.muninn.core.exception.MuninnCommandException;
import io.github.ghiloufibg.muninn.core.exception.MuninnPersistenceException;
import io.github.ghiloufibg.muninn.core.exception.MuninnProtocolException;
import io.github.ghiloufibg.muninn.persistence.CommandLogDecoder;
import io.github.ghiloufibg.muninn.persistence.SnapshotFile;
import io.github.ghiloufibg.muninn.protocol.RespEncoder;
import io.github.ghiloufibg.muninn.protocol.command.CommandParser;
import io.github.ghiloufibg.muninn.protocol.command.ConnectionCommand;
import io.github.ghiloufibg.muninn.protocol.command.ReplicationCommand.Address;
import java.io.BufferedInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The replica's connection to its primary, re-established whenever it breaks. Reading happens on a
 * virtual thread, which hands over to the execution thread and waits for it, so that a fast primary
 * cannot fill the replica's memory with commands.
 */
final class ReplicaLink implements Replication.PrimaryLink {

  private static final Logger LOG = LoggerFactory.getLogger(ReplicaLink.class);
  private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);
  private static final Duration RETRY_DELAY = Duration.ofSeconds(1);
  private static final Duration RECONNECT_DELAY = Duration.ofMillis(20);
  private static final Duration ACKNOWLEDGE_INTERVAL = Duration.ofSeconds(1);
  private static final int READ_BUFFER = 64 * 1024;
  private static final int MAX_LINE = 1024;
  private static final String NO_HISTORY = "?";

  /** What every link of this server shares. */
  record Environment(
      ReplicationConfig config, Path directory, CommandParser parser, Executor executionThread) {}

  private final Address address;
  private final Replication replication;
  private final Environment environment;
  private final Thread thread;
  private volatile Socket socket = new Socket();
  private volatile boolean closed;
  private volatile boolean up;
  private volatile long offset = -1;
  private String historyId = NO_HISTORY;
  private String lastProblem = "";

  private ReplicaLink(
      final Address address, final Replication replication, final Environment environment) {
    this.address = address;
    this.replication = replication;
    this.environment = environment;
    this.thread = Thread.ofVirtual().name("muninn-replica-link").unstarted(this::run);
  }

  static ReplicaLink open(
      final Address address, final Replication replication, final Environment environment) {
    final ReplicaLink link = new ReplicaLink(address, replication, environment);
    link.thread.start();
    return link;
  }

  @Override
  public Address address() {
    return address;
  }

  @Override
  public boolean isUp() {
    return up;
  }

  @Override
  public long offset() {
    return offset;
  }

  @Override
  public void close() {
    closed = true;
    closeSocket();
    thread.interrupt();
  }

  private void run() {
    try {
      while (!closed) {
        final boolean wasUp = connectAndFollow();
        // The sooner a working link is back, the likelier the backlog still covers the gap.
        Thread.sleep(wasUp ? RECONNECT_DELAY : RETRY_DELAY);
      }
    } catch (final InterruptedException _) {
      Thread.currentThread().interrupt();
    }
  }

  /** Returns whether the replica was in sync before the link broke. */
  private boolean connectAndFollow() throws InterruptedException {
    try {
      follow();
    } catch (final IOException failure) {
      report(failure);
    } catch (final MuninnProtocolException
        | MuninnCommandException
        | MuninnPersistenceException failure) {
      // Whatever went wrong, only a full copy is certain to put it right.
      historyId = NO_HISTORY;
      report(failure);
    }
    closeSocket();
    final boolean wasUp = up;
    up = false;
    return wasUp;
  }

  private void follow() throws IOException, InterruptedException {
    final ReplicationConfig config = environment.config();
    socket = new Socket();
    if (closed) {
      return;
    }
    socket.connect(
        new InetSocketAddress(address.host(), address.port()), (int) CONNECT_TIMEOUT.toMillis());
    socket.setTcpNoDelay(true);
    socket.setSoTimeout((int) config.timeout().toMillis());
    final Socket secured =
        config.encrypted()
            ? TlsClient.encrypt(
                socket,
                address.host(),
                address.port(),
                TlsClient.trusting(config.trustedCertificates()))
            : socket;
    final InputStream input = new BufferedInputStream(secured.getInputStream(), READ_BUFFER);
    final OutputStream output = secured.getOutputStream();
    if (!config.password().isEmpty()) {
      send(output, "AUTH", config.password());
      readStatus(input);
    }
    send(output, "REPLSYNC", historyId, Long.toString(historyId.equals(NO_HISTORY) ? -1 : offset));
    final Thread acknowledging =
        Thread.ofVirtual().name("muninn-replica-ack").start(() -> acknowledge(output));
    try {
      synchronize(input);
      up = true;
      lastProblem = "";
      LOG.info("In sync with the primary at {}", address);
      applyStream(input, output);
    } finally {
      acknowledging.interrupt();
    }
  }

  private void synchronize(final InputStream input) throws IOException, InterruptedException {
    final String[] answer = readStatus(input).split(" ");
    if (answer[0].equals("CONTINUE")) {
      return;
    }
    if (!answer[0].equals("FULLRESYNC") || answer.length != 4) {
      throw new MuninnProtocolException("the primary does not speak Muninn's protocol");
    }
    final Path file = Files.createTempFile(environment.directory(), "sync-", ".muninn");
    try {
      receive(input, parse(answer[3]), file);
      onExecutionThread(() -> replication.load(this, new SnapshotFile(file), answer[1]));
    } finally {
      Files.deleteIfExists(file);
    }
    historyId = answer[1];
    offset = parse(answer[2]);
  }

  private static void receive(final InputStream input, final long length, final Path file)
      throws IOException {
    try (OutputStream output = Files.newOutputStream(file)) {
      final byte[] buffer = new byte[READ_BUFFER];
      long remaining = length;
      while (remaining > 0) {
        final int count = input.read(buffer, 0, (int) Math.min(buffer.length, remaining));
        if (count < 0) {
          throw new EOFException("the primary closed the connection");
        }
        output.write(buffer, 0, count);
        remaining -= count;
      }
    }
  }

  private void applyStream(final InputStream input, final OutputStream output)
      throws IOException, InterruptedException {
    final CommandLogDecoder decoder = new CommandLogDecoder();
    final long start = offset;
    final byte[] buffer = new byte[READ_BUFFER];
    int count = input.read(buffer);
    while (count >= 0) {
      decoder.feed(buffer, 0, count);
      final List<List<CommandEngine.Request>> groups = new ArrayList<>();
      Optional<List<List<Bytes>>> group = decoder.next();
      while (group.isPresent()) {
        groups.add(group.get().stream().map(this::parseRequest).toList());
        group = decoder.next();
      }
      if (!groups.isEmpty()) {
        onExecutionThread(() -> replication.apply(this, groups));
        offset = start + decoder.completeBytes();
        if (groups.stream().flatMap(List::stream).anyMatch(ReplicaLink::isPing)) {
          sendAcknowledgement(output);
        }
      }
      count = input.read(buffer);
    }
    throw new EOFException("the primary closed the connection");
  }

  private CommandEngine.Request parseRequest(final List<Bytes> arguments) {
    return new CommandEngine.Request(environment.parser().parse(arguments), arguments);
  }

  private void onExecutionThread(final Runnable task) throws InterruptedException {
    try {
      CompletableFuture.runAsync(task, environment.executionThread()).get();
    } catch (final ExecutionException failure) {
      throw new MuninnProtocolException(failure.getCause().getMessage());
    }
  }

  private void acknowledge(final OutputStream output) {
    try {
      while (true) {
        sendAcknowledgement(output);
        Thread.sleep(ACKNOWLEDGE_INTERVAL);
      }
    } catch (final IOException _) {
      // The reading side notices too, and reconnects.
      closeSocket();
    } catch (final InterruptedException _) {
      Thread.currentThread().interrupt();
    }
  }

  /** An offset means nothing to the primary before both sides agree on the history. */
  private void sendAcknowledgement(final OutputStream output) throws IOException {
    synchronized (output) {
      send(output, "REPLACK", Long.toString(up ? offset : 0));
    }
  }

  private static boolean isPing(final CommandEngine.Request request) {
    return request.command() instanceof ConnectionCommand.Ping;
  }

  private static void send(final OutputStream output, final String... command) throws IOException {
    final RespEncoder encoder = new RespEncoder();
    encoder.encodeRequest(Stream.of(command).map(Bytes::of).toList());
    encoder.drainTo(output);
  }

  private static String readStatus(final InputStream input) throws IOException {
    final StringBuilder line = new StringBuilder();
    int next = input.read();
    while (next != '\n') {
      if (next < 0) {
        throw new EOFException("the primary closed the connection");
      }
      if (line.length() == MAX_LINE) {
        throw new MuninnProtocolException("the primary does not speak Muninn's protocol");
      }
      line.append((char) next);
      next = input.read();
    }
    final String text = line.toString().strip();
    if (!text.startsWith("+")) {
      throw new MuninnProtocolException("the primary answered: " + text);
    }
    return text.substring(1);
  }

  private static long parse(final String number) {
    try {
      return Long.parseLong(number);
    } catch (final NumberFormatException _) {
      throw new MuninnProtocolException("the primary sent an invalid number");
    }
  }

  /** Reports a lasting problem once rather than at every attempt. */
  private void report(final Exception failure) {
    final String problem = String.valueOf(failure.getMessage());
    if (!closed && !problem.equals(lastProblem)) {
      LOG.warn("Lost the primary at {}, and will keep trying: {}", address, problem);
      lastProblem = problem;
    }
  }

  private void closeSocket() {
    try {
      socket.close();
    } catch (final IOException failure) {
      LOG.debug("Closing the link failed: {}", failure.getMessage());
    }
  }
}
