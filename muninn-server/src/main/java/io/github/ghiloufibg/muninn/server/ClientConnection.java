package io.github.ghiloufibg.muninn.server;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.core.exception.MuninnCommandException;
import io.github.ghiloufibg.muninn.core.exception.MuninnProtocolException;
import io.github.ghiloufibg.muninn.protocol.ProtocolVersion;
import io.github.ghiloufibg.muninn.protocol.RequestDecoder;
import io.github.ghiloufibg.muninn.protocol.Resp;
import io.github.ghiloufibg.muninn.protocol.RespEncoder;
import io.github.ghiloufibg.muninn.protocol.RespLimits;
import io.github.ghiloufibg.muninn.protocol.command.CommandParser;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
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

    record Close() implements Outgoing {}
  }

  private final Transport transport;
  private final CommandParser parser;
  private final long maxPushBytes;
  private final RespLimits limits;
  private final RequestDecoder decoder;
  private final ExecutionLoop loop;
  private final CommandEngine engine;
  private final Session session = new Session(this);
  private final BlockingQueue<Outgoing> outgoing = new LinkedBlockingQueue<>();
  private final Semaphore requestSlots = new Semaphore(MAX_REQUESTS_IN_FLIGHT);
  private final AtomicLong pendingPushBytes = new AtomicLong();
  private volatile boolean writerDone;
  private Thread writer;
  private boolean overflowed;
  private boolean authenticating;

  ClientConnection(
      final Transport transport,
      final CommandParser parser,
      final RespLimits limits,
      final long maxPushBytes,
      final ExecutionLoop loop,
      final CommandEngine engine) {
    this.transport = transport;
    this.parser = parser;
    this.maxPushBytes = maxPushBytes;
    this.limits = limits;
    this.decoder = new RequestDecoder(limits);
    this.loop = loop;
    this.engine = engine;
  }

  /** Starts serving the client, and calls back once the connection is closed. */
  void start(final Runnable onClosed) {
    loop.submit(() -> engine.connect(session));
    Thread.ofVirtual().name("muninn-reader").start(this::readRequests);
    writer =
        Thread.ofVirtual()
            .name("muninn-writer")
            .start(
                () -> {
                  writeReplies();
                  onClosed.run();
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
    if (writerDone || overflowed) {
      return;
    }
    final long bytes = sizeOf(message);
    if (pendingPushBytes.addAndGet(bytes) > maxPushBytes) {
      overflowed = true;
      LOG.warn("Disconnecting a subscriber that is more than {} bytes behind", maxPushBytes);
      Thread.ofVirtual().name("muninn-closer").start(this::closeNow);
      return;
    }
    outgoing.add(new Outgoing.Push(message, bytes));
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

  private void encode(final Outgoing next, final RespEncoder encoder) {
    switch (next) {
      case Outgoing.Reply reply -> {
        encoder.encode(reply.value());
        requestSlots.release();
      }
      case Outgoing.Push push -> {
        encoder.encode(push.message());
        pendingPushBytes.addAndGet(-push.bytes());
      }
      case Outgoing.UseProtocol change -> encoder.useVersion(change.version());
      case Outgoing.Close _ -> throw new IllegalArgumentException("nothing to encode");
    }
  }

  /** Gives the replies already sent some time to reach the client, then closes regardless. */
  void finish(final Duration patience) {
    try {
      if (!patience.isPositive() || !writer.join(patience)) {
        closeNow();
      }
    } catch (final InterruptedException _) {
      Thread.currentThread().interrupt();
      closeNow();
    }
  }

  private void closeNow() {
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
        encode(next, encoder);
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
