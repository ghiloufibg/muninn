package io.github.ghiloufibg.muninn.server;

/** Half-open index range resolved from inclusive bounds, where negatives count from the end. */
record IndexRange(int from, int to) {

  private static final IndexRange EMPTY = new IndexRange(0, 0);

  static IndexRange resolve(final long start, final long stop, final int size) {
    final long from = Math.max(0, fromEnd(start, size));
    final long last = Math.min(size - 1L, fromEnd(stop, size));
    return from > last ? EMPTY : new IndexRange((int) from, (int) last + 1);
  }

  /** Returns -1 if the index is out of bounds. */
  static int resolveIndex(final long index, final int size) {
    final long resolved = fromEnd(index, size);
    return resolved < 0 || resolved >= size ? -1 : (int) resolved;
  }

  private static long fromEnd(final long index, final int size) {
    return index < 0 ? index + size : index;
  }
}
