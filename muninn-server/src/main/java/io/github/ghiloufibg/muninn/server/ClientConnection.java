package io.github.ghiloufibg.muninn.server;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.core.exception.MuninnCommandException;
import io.github.ghiloufibg.muninn.core.exception.MuninnProtocolException;
import io.github.ghiloufibg.muninn.persistence.ChunkedBuffer;
import io.github.ghiloufibg.muninn.persistence.SnapshotFile;
import io.github.ghiloufibg.muninn.protocol.ProtocolVersion;
import io.github.ghiloufibg.muninn.protocol.RequestDecoder;
import io.github.ghiloufibg.muninn.protocol.Resp;
import io.github.ghiloufibg.muninn.protocol.RespEncoder;
import io.github.ghiloufibg.muninn.protocol.RespLimits;
import io.github.ghiloufibg.muninn.protocol.command.CommandParser;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.channels.Channels;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Socket side of one client: a virtual thread that reads and parses, and another that encodes and
 * writes. Splitting them lets a client pipeline requests and receive messages it did not ask for.
 */
final class ClientConnection implements ReplyChannel {

  private static final Logger LOG = LoggerFactory.getLogger(ClientConnection.class);
  private static final Duration ANSWER_TIMEOUT = Duration.ofSeconds(30);
  private static final int READ_BUFFER = 16 * 1024;
  private static final int WRITE_BATCH = 64 * 1024;
  private static final long PUSH_OVERHEAD = 16;
  private static final int MAX_REQUESTS_IN_FLIGHT = 1024;

  private sealed interface Outgoing {
    record Reply(Resp value) implements Outgoing {}

    record Push(Resp message, long bytes) implements Outgoing {}

    record UseProtocol(ProtocolVersion version) implements Outgoing {}

    record Commands(byte[] encoded) implements Outgoing {}

    record Snapshot(ChunkedBuffer content) implements Outgoing {}

    record Close() implements Outgoing {}
  }

  /** How many bytes a client may be behind on what it did not ask for one by one. */
  record OutputLimits(long subscriber, long replica) {}

  private final Transport transport;
  private final CommandParser parser;
  private final OutputLimits outputLimits;
  private final RespLimits limits;
  private final RequestDecoder decoder;
  private final ExecutionLoop loop;
  private final CommandEngine engine;
  private final Session session;
  private final BlockingQueue<Outgoing> outgoing = new LinkedBlockingQueue<>();
  private final Semaphore requestSlots = new Semaphore(MAX_REQUESTS_IN_FLIGHT);
  private final AtomicLong pendingPushBytes = new AtomicLong();
  private volatile boolean writerDone;
  private final CountDownLatch finished = new CountDownLatch(1);
  private boolean overflowed;
  private boolean authenticating;

  ClientConnection(
      final Transport transport,
      final CommandParser parser,
      final RespLimits limits,
      final OutputLimits outputLimits,
      final ExecutionLoop loop,
      final CommandEngine engine) {
    this.transport = transport;
    this.session = new Session(this, transport.remoteAddress(), transport.localAddress());
    this.parser = parser;
    this.outputLimits = outputLimits;
    this.limits = limits;
    this.decoder = new RequestDecoder(limits);
    this.loop = loop;
    this.engine = engine;
  }

  /** Starts serving the client, and calls back once the connection is closed. */
  void start(final Runnable onClosed) {
    loop.submit(() -> engine.connect(session));
    Thread.ofVirtual().name("muninn-reader").start(this::readRequests);
    Thread.ofVirtual()
        .name("muninn-writer")
        .start(
            () -> {
              writeReplies();
              onClosed.run();
              finished.countDown();
            });
  }

  @Override
  public void reply(final Resp reply) {
    if (!writerDone) {
      outgoing.add(new Outgoing.Reply(reply));
    }
  }

  /**
   * Published messages are not limited by the client's own requests, so a subscriber that reads too
   * slowly would fill the memory. It is disconnected instead, without waiting for it to catch up.
   */
  @Override
  public void push(final Resp message) {
    final long bytes = sizeOf(message);
    if (reserve(bytes, outputLimits.subscriber())) {
      outgoing.add(new Outgoing.Push(message, bytes));
    }
  }

  @Override
  public void stream(final byte[] commands) {
    if (reserve(commands.length, outputLimits.replica())) {
      outgoing.add(new Outgoing.Commands(commands));
    }
  }

  @Override
  public void sendSnapshot(final ChunkedBuffer snapshot) {
    if (!writerDone) {
      outgoing.add(new Outgoing.Snapshot(snapshot));
    }
  }

  @Override
  public void skipReply() {
    requestSlots.release();
  }

  private boolean reserve(final long bytes, final long limit) {
    if (writerDone || overflowed) {
      return false;
    }
    if (pendingPushBytes.addAndGet(bytes) > limit) {
      overflowed = true;
      LOG.warn("Disconnecting a subscriber or replica that is more than {} bytes behind", limit);
      Thread.ofVirtual().name("muninn-closer").start(this::closeNow);
      return false;
    }
    return true;
  }

  @Override
  public void useProtocol(final ProtocolVersion version) {
    outgoing.add(new Outgoing.UseProtocol(version));
  }

  @Override
  public void closeAfterReplies() {
    outgoing.add(new Outgoing.Close());
  }

  private void readRequests() {
    try {
      transport.prepare();
      if (!isAuthenticated()) {
        decoder.useLimits(RespLimits.UNAUTHENTICATED);
        authenticating = true;
      }
      final InputStream input = transport.input();
      final byte[] buffer = new byte[READ_BUFFER];
      int count = input.read(buffer);
      while (count >= 0 && !writerDone) {
        decoder.feed(buffer, 0, count);
        submitDecodedRequests();
        count = input.read(buffer);
      }
    } catch (final MuninnProtocolException error) {
      loop.submit(() -> engine.rejectProtocol(session, error.getMessage()));
      return;
    } catch (final IOException failure) {
      LOG.debug("Client read failed: {}", failure.getMessage());
    } catch (final InterruptedException _) {
      Thread.currentThread().interrupt();
    }
    loop.submit(() -> engine.disconnect(session));
  }

  private void submitDecodedRequests() throws InterruptedException {
    Optional<List<Bytes>> request = decoder.next();
    while (request.isPresent()) {
      // Waiting here stops reading from clients that send faster than they collect replies.
      requestSlots.acquire();
      submit(request.get());
      // Requests after a login are read only once it is known to have worked.
      if (authenticating && isAuthenticated()) {
        decoder.useLimits(limits);
        authenticating = false;
      }
      request = decoder.next();
    }
  }

  /** Asks the execution thread, after it has handled everything submitted before. */
  private boolean isAuthenticated() throws InterruptedException {
    final CompletableFuture<Boolean> answer = new CompletableFuture<>();
    loop.submit(() -> answer.complete(session.isAuthenticated()));
    try {
      return answer.get(ANSWER_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
    } catch (final ExecutionException | TimeoutException _) {
      // The server is stopping, and will close this connection.
      return false;
    }
  }

  private void submit(final List<Bytes> arguments) {
    try {
      final CommandEngine.Request request =
          new CommandEngine.Request(parser.parse(arguments), arguments);
      loop.submit(() -> engine.handle(session, request));
    } catch (final MuninnCommandException error) {
      loop.submit(() -> engine.reject(session, error));
    }
  }

  private void write(final Outgoing next, final RespEncoder encoder, final OutputStream output)
      throws IOException {
    switch (next) {
      case Outgoing.Reply reply -> {
        encoder.encode(reply.value());
        requestSlots.release();
      }
      case Outgoing.Push push -> {
        encoder.encode(push.message());
        pendingPushBytes.addAndGet(-push.bytes());
      }
      case Outgoing.Commands commands -> {
        encoder.drainTo(output);
        output.write(commands.encoded());
        pendingPushBytes.addAndGet(-commands.encoded().length);
      }
      case Outgoing.Snapshot snapshot -> {
        encoder.drainTo(output);
        SnapshotFile.transfer(snapshot.content(), Channels.newChannel(output));
      }
      case Outgoing.UseProtocol change -> encoder.useVersion(change.version());
      case Outgoing.Close _ -> throw new IllegalArgumentException("nothing to encode");
    }
  }

  /** Gives the replies already sent some time to reach the client, then closes regardless. */
  void finish(final Duration patience) {
    try {
      if (!finished.await(patience.toNanos(), TimeUnit.NANOSECONDS)) {
        closeNow();
      }
    } catch (final InterruptedException _) {
      Thread.currentThread().interrupt();
      closeNow();
    }
  }

  @Override
  public void closeNow() {
    try {
      transport.abort();
    } catch (final IOException failure) {
      LOG.debug("Client close failed: {}", failure.getMessage());
    }
  }

  private static long sizeOf(final Resp message) {
    return switch (message) {
      case Resp.PushMessage push ->
          PUSH_OVERHEAD + push.elements().stream().mapToLong(ClientConnection::sizeOf).sum();
      case Resp.BulkString bulk -> PUSH_OVERHEAD + bulk.value().length();
      default -> PUSH_OVERHEAD;
    };
  }

  private void writeReplies() {
    try (transport) {
      final OutputStream output = transport.output();
      final RespEncoder encoder = new RespEncoder();
      Outgoing next = outgoing.take();
      while (!(next instanceof Outgoing.Close)) {
        write(next, encoder, output);
        if (outgoing.isEmpty() || encoder.length() >= WRITE_BATCH) {
          encoder.drainTo(output);
        }
        next = outgoing.take();
      }
      encoder.drainTo(output);
    } catch (final IOException failure) {
      LOG.debug("Client write failed: {}", failure.getMessage());
    } catch (final InterruptedException _) {
      Thread.currentThread().interrupt();
    } finally {
      writerDone = true;
      // Frees a reader waiting for a slot, so that it can notice the socket is gone.
      requestSlots.release(MAX_REQUESTS_IN_FLIGHT);
      outgoing.clear();
    }
  }
}
