package io.github.ghiloufibg.muninn.store;

import io.github.ghiloufibg.muninn.core.Bytes;
import java.util.function.ToLongFunction;

/** A {@link Dict} that also tracks the estimated size of what it holds. */
final class DictStorage<V> {

  private static final int REFERENCE = 4;

  private final Dict<V> dict = new Dict<>();
  private final ToLongFunction<V> valueSize;
  private long contentBytes;

  DictStorage(final ToLongFunction<V> valueSize) {
    this.valueSize = valueSize;
  }

  Dict<V> dict() {
    return dict;
  }

  boolean put(final Bytes key, final V value) {
    final V previous = dict.put(key, value);
    contentBytes += valueSize.applyAsLong(value);
    if (previous != null) {
      contentBytes -= valueSize.applyAsLong(previous);
      return false;
    }
    contentBytes += MemoryEstimates.DICT_NODE + MemoryEstimates.of(key);
    return true;
  }

  V remove(final Bytes key) {
    final V removed = dict.remove(key);
    if (removed != null) {
      contentBytes -=
          MemoryEstimates.DICT_NODE + MemoryEstimates.of(key) + valueSize.applyAsLong(removed);
    }
    return removed;
  }

  long sizeInBytes() {
    return MemoryEstimates.OBJECT + (long) dict.capacity() * REFERENCE + contentBytes;
  }
}
