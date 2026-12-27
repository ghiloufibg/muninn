package io.github.ghiloufibg.muninn.server;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.core.exception.MuninnCommandException;
import io.github.ghiloufibg.muninn.core.exception.MuninnProtocolException;
import io.github.ghiloufibg.muninn.protocol.RequestDecoder;
import io.github.ghiloufibg.muninn.protocol.Resp;
import io.github.ghiloufibg.muninn.protocol.RespEncoder;
import io.github.ghiloufibg.muninn.protocol.RespLimits;
import io.github.ghiloufibg.muninn.protocol.command.CommandParser;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.Semaphore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Socket side of one client: a virtual thread that reads and parses, and another that encodes and
 * writes. Splitting them lets a client pipeline requests and receive messages it did not ask for.
 */
final class ClientConnection implements ReplyChannel {

  private static final Logger LOG = LoggerFactory.getLogger(ClientConnection.class);
  private static final int READ_BUFFER = 16 * 1024;
  private static final int WRITE_BATCH = 64 * 1024;
  private static final int MAX_REQUESTS_IN_FLIGHT = 1024;

  private sealed interface Outgoing {
    record Reply(Resp value) implements Outgoing {}

    record Close() implements Outgoing {}
  }

  private final Socket socket;
  private final CommandParser parser;
  private final RequestDecoder decoder;
  private final ExecutionLoop loop;
  private final CommandEngine engine;
  private final Session session = new Session(this);
  private final BlockingQueue<Outgoing> outgoing = new LinkedBlockingQueue<>();
  private final Semaphore requestSlots = new Semaphore(MAX_REQUESTS_IN_FLIGHT);
  private volatile boolean writerDone;

  ClientConnection(
      final Socket socket,
      final CommandParser parser,
      final RespLimits limits,
      final ExecutionLoop loop,
      final CommandEngine engine) {
    this.socket = socket;
    this.parser = parser;
    this.decoder = new RequestDecoder(limits);
    this.loop = loop;
    this.engine = engine;
  }

  void start() {
    loop.submit(() -> engine.connect(session));
    Thread.ofVirtual().name("muninn-reader").start(this::readRequests);
    Thread.ofVirtual().name("muninn-writer").start(this::writeReplies);
  }

  @Override
  public void reply(final Resp reply) {
    if (!writerDone) {
      outgoing.add(new Outgoing.Reply(reply));
    }
  }

  @Override
  public void closeAfterReplies() {
    outgoing.add(new Outgoing.Close());
  }

  private void readRequests() {
    try {
      final InputStream input = socket.getInputStream();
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
      request = decoder.next();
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

  private void writeReplies() {
    try (socket) {
      final OutputStream output = socket.getOutputStream();
      final RespEncoder encoder = new RespEncoder();
      Outgoing next = outgoing.take();
      while (next instanceof Outgoing.Reply reply) {
        encoder.encode(reply.value());
        requestSlots.release();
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
