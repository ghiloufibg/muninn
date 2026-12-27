package io.github.ghiloufibg.muninn.server;

import java.util.Optional;

/**
 * The most recent part of the replication stream, from which replicas catch up on what they missed.
 */
final class ReplicationBacklog {

  private final byte[] ring;
  private long end;

  ReplicationBacklog(final int capacity) {
    this.ring = new byte[capacity];
  }

  /** How many bytes were ever added, which is the offset of the next one. */
  long end() {
    return end;
  }

  long size() {
    return Math.min(end, ring.length);
  }

  void append(final byte[] data) {
    final int kept = Math.min(data.length, ring.length);
    final int position = (int) ((end + data.length - kept) % ring.length);
    final int untilWrap = Math.min(kept, ring.length - position);
    System.arraycopy(data, data.length - kept, ring, position, untilWrap);
    System.arraycopy(data, data.length - kept + untilWrap, ring, 0, kept - untilWrap);
    end += data.length;
  }

  /** Returns everything from an offset on, unless some of it is gone or it was never reached. */
  Optional<byte[]> since(final long offset) {
    if (offset < end - size() || offset > end) {
      return Optional.empty();
    }
    final byte[] missed = new byte[(int) (end - offset)];
    final int position = (int) (offset % ring.length);
    final int untilWrap = Math.min(missed.length, ring.length - position);
    System.arraycopy(ring, position, missed, 0, untilWrap);
    System.arraycopy(ring, 0, missed, untilWrap, missed.length - untilWrap);
    return Optional.of(missed);
  }
}
