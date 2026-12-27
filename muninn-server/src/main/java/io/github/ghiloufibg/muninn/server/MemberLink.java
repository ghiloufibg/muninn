package io.github.ghiloufibg.muninn.server;

import io.github.ghiloufibg.muninn.core.exception.MuninnProtocolException;
import io.github.ghiloufibg.muninn.protocol.command.ReplicationCommand.Address;
import io.github.ghiloufibg.muninn.protocol.command.ReplicationCommand.DataPosition;
import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Carries messages to one other member and its answers back, on a virtual thread. A message that
 * could not be sent yet gives way to a newer one, as only the latest matters.
 */
final class MemberLink implements Failover.Link {

  private static final Logger LOG = LoggerFactory.getLogger(MemberLink.class);
  private static final int ANSWER_FIELDS = 5;

  private final Address member;
  private final ReplicationConfig config;
  private final Duration timeout;
  private final BlockingQueue<Failover.Envelope> latest = new ArrayBlockingQueue<>(1);
  private final Thread thread;
  private volatile ServerConnection connection;
  private volatile boolean closed;
  private String lastProblem = "";

  private MemberLink(final Address member, final ReplicationConfig config, final Duration timeout) {
    this.member = member;
    this.config = config;
    this.timeout = timeout;
    this.thread = Thread.ofVirtual().name("muninn-member-link").unstarted(this::run);
  }

  static MemberLink open(
      final Address member, final ReplicationConfig config, final Duration timeout) {
    final MemberLink link = new MemberLink(member, config, timeout);
    link.thread.start();
    return link;
  }

  /** Called by the execution thread only, so nothing refills the queue in between. */
  @Override
  public void send(final Failover.Envelope envelope) {
    latest.poll();
    latest.add(envelope);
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
        exchange(latest.take());
      }
    } catch (final InterruptedException _) {
      Thread.currentThread().interrupt();
    }
  }

  private void exchange(final Failover.Envelope envelope) {
    try {
      final boolean reused = connection != null;
      try {
        attempt(envelope);
      } catch (final IOException failure) {
        if (!reused) {
          throw failure;
        }
        // The member may have restarted since the last message.
        disconnect();
        attempt(envelope);
      }
      if (!lastProblem.isEmpty()) {
        LOG.info("The member {} can be reached again", member);
        lastProblem = "";
      }
    } catch (final IOException | MuninnProtocolException failure) {
      disconnect();
      report(failure);
    }
  }

  private void attempt(final Failover.Envelope envelope) throws IOException {
    if (connection == null) {
      final ServerConnection fresh = new ServerConnection();
      connection = fresh;
      if (closed) {
        disconnect();
        throw new IOException("closed");
      }
      fresh.open(member, config, timeout, timeout);
    }
    final ServerConnection current = connection;
    if (current == null) {
      throw new IOException("closed");
    }
    current.send(envelope.command());
    envelope.onAnswer().accept(parse(current.readStatus()));
  }

  private static Election.Answer parse(final String status) {
    final String[] fields = status.split(" ");
    if (fields.length != ANSWER_FIELDS) {
      throw new MuninnProtocolException("the other server does not speak Muninn's protocol");
    }
    try {
      return new Election.Answer(
          Long.parseLong(fields[0]),
          fields[1].equals("1"),
          new DataPosition(
              Long.parseLong(fields[2]), Long.parseLong(fields[3]), fields[4].equals("1")));
    } catch (final NumberFormatException _) {
      throw new MuninnProtocolException("the other server sent an invalid number");
    }
  }

  private void report(final Exception failure) {
    final String problem = String.valueOf(failure.getMessage());
    if (!closed && !problem.equals(lastProblem)) {
      LOG.warn("Cannot reach the member {}, and will keep trying: {}", member, problem);
      lastProblem = problem;
    }
  }

  private void disconnect() {
    final ServerConnection current = connection;
    connection = null;
    if (current != null) {
      try {
        current.close();
      } catch (final IOException failure) {
        LOG.debug("Closing the link failed: {}", failure.getMessage());
      }
    }
  }
}
