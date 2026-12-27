package io.github.ghiloufibg.muninn.core;

import java.util.Optional;

/** Identifies a stream entry. Both parts are unsigned. */
public record StreamId(long millis, long sequence) implements Comparable<StreamId> {

  public static final StreamId MIN = new StreamId(0, 0);
  public static final StreamId MAX = new StreamId(-1, -1);

  /** Reads {@code millis-sequence}, or only the first part, combined with the given sequence. */
  public static Optional<StreamId> parse(final String text, final long defaultSequence) {
    final int dash = text.indexOf('-');
    try {
      return Optional.of(
          dash < 0
              ? new StreamId(parsePart(text), defaultSequence)
              : new StreamId(
                  parsePart(text.substring(0, dash)), parsePart(text.substring(dash + 1))));
    } catch (final NumberFormatException _) {
      return Optional.empty();
    }
  }

  private static long parsePart(final String text) {
    if (text.startsWith("+")) {
      throw new NumberFormatException("signs are not allowed");
    }
    return Long.parseUnsignedLong(text);
  }

  /** The smallest greater ID, unless this is the greatest. */
  public Optional<StreamId> next() {
    if (equals(MAX)) {
      return Optional.empty();
    }
    return Optional.of(
        sequence == -1 ? new StreamId(millis + 1, 0) : new StreamId(millis, sequence + 1));
  }

  /** The greatest smaller ID, unless this is the smallest. */
  public Optional<StreamId> previous() {
    if (equals(MIN)) {
      return Optional.empty();
    }
    return Optional.of(
        sequence == 0 ? new StreamId(millis - 1, -1) : new StreamId(millis, sequence - 1));
  }

  @Override
  public int compareTo(final StreamId other) {
    final int order = Long.compareUnsigned(millis, other.millis);
    return order != 0 ? order : Long.compareUnsigned(sequence, other.sequence);
  }

  @Override
  public String toString() {
    return Long.toUnsignedString(millis) + "-" + Long.toUnsignedString(sequence);
  }
}
