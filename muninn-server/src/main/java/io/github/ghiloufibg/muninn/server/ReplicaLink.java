package io.github.ghiloufibg.muninn.server;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.core.exception.MuninnCommandException;
import io.github.ghiloufibg.muninn.core.exception.MuninnPersistenceException;
import io.github.ghiloufibg.muninn.core.exception.MuninnProtocolException;
import io.github.ghiloufibg.muninn.persistence.CommandLogDecoder;
import io.github.ghiloufibg.muninn.persistence.ReplicationPosition;
import io.github.ghiloufibg.muninn.persistence.SnapshotFile;
import io.github.ghiloufibg.muninn.protocol.command.CommandParser;
import io.github.ghiloufibg.muninn.protocol.command.ConnectionCommand;
import io.github.ghiloufibg.muninn.protocol.command.ReplicationCommand.Address;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.function.Supplier;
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
  private static final String NO_HISTORY = "?";

  /** What every link of this server shares. */
  record Environment(
      ReplicationConfig config, Path directory, CommandParser parser, Executor executionThread) {}

  private final Address address;
  private final Replication replication;
  private final Environment environment;
  private final Thread thread;
  private volatile ServerConnection connection = new ServerConnection();
  private volatile boolean closed;
  private volatile boolean up;
  private volatile long offset;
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
  public void reconnect() {
    disconnect();
  }

  @Override
  public void close() {
    closed = true;
    disconnect();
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
      report(failure);
    }
    disconnect();
    final boolean wasUp = up;
    up = false;
    return wasUp;
  }

  private void follow() throws IOException, InterruptedException {
    final ReplicationConfig config = environment.config();
    final ServerConnection primary = new ServerConnection();
    connection = primary;
    if (closed) {
      return;
    }
    primary.open(address, config, CONNECT_TIMEOUT, config.timeout());
    final Optional<ReplicationPosition> held = onExecutionThread(() -> replication.position(this));
    primary.send(
        "REPLSYNC",
        held.map(position -> position.historyId().toString()).orElse(NO_HISTORY),
        Long.toString(held.map(ReplicationPosition::offset).orElse(-1L)));
    final Thread acknowledging =
        Thread.ofVirtual().name("muninn-replica-ack").start(() -> acknowledge(primary));
    try {
      offset = synchronize(primary, held);
      onExecutionThread(
          () -> {
            replication.inSync(this);
            return offset;
          });
      up = true;
      lastProblem = "";
      LOG.info("In sync with the primary at {}", address);
      applyStreamOrStartOver(primary);
    } finally {
      acknowledging.interrupt();
    }
  }

  /** Returns the offset at which the primary's changes start. */
  private long synchronize(final ServerConnection primary, final Optional<ReplicationPosition> held)
      throws IOException, InterruptedException {
    final String[] answer = primary.readStatus().split(" ");
    if (answer[0].equals("CONTINUE") && held.isPresent()) {
      final Optional<Bytes> historyId = Stream.of(answer).skip(1).map(Bytes::of).findFirst();
      onExecutionThread(
          () -> {
            replication.resume(this, historyId);
            return historyId;
          });
      LOG.info("Continuing with what was missed from the primary at {}", address);
      return held.get().offset();
    }
    // Which database is selected is only said if it is not the first.
    if (!answer[0].equals("FULLRESYNC") || answer.length < 4 || answer.length > 5) {
      throw new MuninnProtocolException("the primary does not speak Muninn's protocol");
    }
    final ReplicationPosition reached =
        new ReplicationPosition(
            Bytes.of(answer[1]), parse(answer[2]), answer.length == 5 ? (int) parse(answer[4]) : 0);
    LOG.info("Copying all data from the primary at {}", address);
    final Path file = Files.createTempFile(environment.directory(), "sync-", ".muninn");
    try {
      receive(primary.input(), parse(answer[3]), file);
      onExecutionThread(
          () -> {
            replication.load(this, new SnapshotFile(file), reached);
            return reached;
          });
    } finally {
      Files.deleteIfExists(file);
    }
    return reached.offset();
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

  private void applyStreamOrStartOver(final ServerConnection primary)
      throws IOException, InterruptedException {
    try {
      applyStream(primary);
    } catch (final MuninnProtocolException | MuninnCommandException failure) {
      // Whatever went wrong, only a full copy is certain to put it right.
      onExecutionThread(
          () -> {
            replication.distrustData(this);
            return failure;
          });
      throw failure;
    }
  }

  private void applyStream(final ServerConnection primary)
      throws IOException, InterruptedException {
    final CommandLogDecoder decoder = new CommandLogDecoder();
    final InputStream input = primary.input();
    final ByteArrayOutputStream received = new ByteArrayOutputStream();
    long applied = 0;
    final byte[] buffer = new byte[READ_BUFFER];
    int count = input.read(buffer);
    while (count >= 0) {
      decoder.feed(buffer, 0, count);
      received.write(buffer, 0, count);
      final List<List<CommandEngine.Request>> groups = new ArrayList<>();
      Optional<List<List<Bytes>>> group = decoder.next();
      while (group.isPresent()) {
        groups.add(group.get().stream().map(this::parseRequest).toList());
        group = decoder.next();
      }
      if (!groups.isEmpty()) {
        final int complete = (int) (decoder.completeBytes() - applied);
        final byte[] content = received.toByteArray();
        final byte[] commands = Arrays.copyOf(content, complete);
        received.reset();
        received.write(content, complete, content.length - complete);
        applied += complete;
        offset = onExecutionThread(() -> replication.apply(this, groups, commands));
        if (groups.stream().flatMap(List::stream).anyMatch(ReplicaLink::isPing)) {
          sendAcknowledgement(primary);
        }
      }
      count = input.read(buffer);
    }
    throw new EOFException("the primary closed the connection");
  }

  private CommandEngine.Request parseRequest(final List<Bytes> arguments) {
    return new CommandEngine.Request(environment.parser().parse(arguments), arguments);
  }

  private <T> T onExecutionThread(final Supplier<T> task) throws InterruptedException {
    try {
      return CompletableFuture.supplyAsync(task, environment.executionThread()).get();
    } catch (final ExecutionException failure) {
      throw new MuninnProtocolException(failure.getCause().getMessage());
    }
  }

  private void acknowledge(final ServerConnection primary) {
    try {
      while (true) {
        sendAcknowledgement(primary);
        Thread.sleep(ACKNOWLEDGE_INTERVAL);
      }
    } catch (final IOException _) {
      // The reading side notices too, and reconnects.
      disconnect();
    } catch (final InterruptedException _) {
      Thread.currentThread().interrupt();
    }
  }

  /** An offset means nothing to the primary before both sides agree on the history. */
  private void sendAcknowledgement(final ServerConnection primary) throws IOException {
    primary.send("REPLACK", Long.toString(up ? offset : 0));
  }

  private static boolean isPing(final CommandEngine.Request request) {
    return request.command() instanceof ConnectionCommand.Ping;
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

  private void disconnect() {
    try {
      connection.close();
    } catch (final IOException failure) {
      LOG.debug("Closing the link failed: {}", failure.getMessage());
    }
  }
}
