package io.github.ghiloufibg.muninn.core;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/** Immutable, binary-safe byte string. Callers hand over ownership of any array they wrap. */
public final class Bytes implements Comparable<Bytes> {

  public static final Bytes EMPTY = new Bytes(new byte[0]);

  private final byte[] data;
  private final int hash;

  private Bytes(final byte[] data) {
    this.data = data;
    this.hash = spread(Arrays.hashCode(data));
  }

  public static Bytes wrap(final byte[] data) {
    return data.length == 0 ? EMPTY : new Bytes(data);
  }

  public static Bytes of(final String text) {
    return wrap(text.getBytes(StandardCharsets.UTF_8));
  }

  public static Bytes of(final long number) {
    return of(Long.toString(number));
  }

  public int length() {
    return data.length;
  }

  public byte byteAt(final int index) {
    return data[index];
  }

  /** The backing array, exposed to avoid copies on the I/O path. It must not be modified. */
  public byte[] array() {
    return data;
  }

  public Bytes slice(final int from, final int to) {
    return from == 0 && to == data.length ? this : wrap(Arrays.copyOfRange(data, from, to));
  }

  public Bytes concat(final Bytes other) {
    final byte[] joined = Arrays.copyOf(data, Math.addExact(data.length, other.data.length));
    System.arraycopy(other.data, 0, joined, data.length, other.data.length);
    return wrap(joined);
  }

  @Override
  public int compareTo(final Bytes other) {
    return Arrays.compareUnsigned(data, other.data);
  }

  @Override
  public boolean equals(final Object other) {
    return this == other
        || other instanceof Bytes that && hash == that.hash && Arrays.equals(data, that.data);
  }

  @Override
  public int hashCode() {
    return hash;
  }

  @Override
  public String toString() {
    return new String(data, StandardCharsets.UTF_8);
  }

  // Tables index by the low bits, which Arrays.hashCode barely mixes for short similar keys.
  private static int spread(final int hash) {
    final int mixed = (hash ^ (hash >>> 16)) * 0x85ebca6b;
    return mixed ^ (mixed >>> 13);
  }
}
