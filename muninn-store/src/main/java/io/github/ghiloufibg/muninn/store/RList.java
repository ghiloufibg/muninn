package io.github.ghiloufibg.muninn.store;

import io.github.ghiloufibg.muninn.core.Bytes;
import java.util.ArrayList;
import java.util.List;

public final class RList implements RedisValue {

  private final EncodingLimits limits;
  private Sequence elements = new ListPack();

  public RList(final EncodingLimits limits) {
    this.limits = limits;
  }

  public int size() {
    return elements.size();
  }

  public void addFirst(final Bytes value) {
    insert(0, value);
  }

  public void addLast(final Bytes value) {
    insert(size(), value);
  }

  public void insert(final int index, final Bytes value) {
    convertIfNeeded(size() + 1, value);
    elements.insert(index, value);
  }

  public Bytes get(final int index) {
    return elements.get(index);
  }

  public void set(final int index, final Bytes value) {
    convertIfNeeded(size(), value);
    elements.set(index, value);
  }

  public Bytes removeFirst() {
    return elements.remove(0);
  }

  public Bytes removeLast() {
    return elements.remove(size() - 1);
  }

  public int indexOf(final Bytes value) {
    return range(0, size()).indexOf(value);
  }

  /** Copies the indexes from {@code from} (inclusive) to {@code to} (exclusive). */
  public List<Bytes> range(final int from, final int to) {
    final List<Bytes> values = new ArrayList<>(Math.max(0, to - from));
    elements.forEach(from, to, values::add);
    return values;
  }

  /** Keeps only the indexes from {@code from} (inclusive) to {@code to} (exclusive). */
  public void trim(final int from, final int to) {
    for (int excess = size() - to; excess > 0; excess--) {
      removeLast();
    }
    for (int excess = from; excess > 0; excess--) {
      removeFirst();
    }
  }

  /** Removes up to {@code limit} equal elements, scanning from the tail when asked to. */
  public int removeMatching(final Bytes value, final int limit, final boolean fromTail) {
    final List<Bytes> scanned = range(0, size());
    final List<Bytes> kept = new ArrayList<>(scanned.size());
    int removed = 0;
    for (final Bytes element : fromTail ? scanned.reversed() : scanned) {
      if (removed < limit && element.equals(value)) {
        removed++;
      } else {
        kept.add(element);
      }
    }
    if (removed > 0) {
      rebuild(fromTail ? kept.reversed() : kept);
    }
    return removed;
  }

  @Override
  public ValueType type() {
    return ValueType.LIST;
  }

  @Override
  public Encoding encoding() {
    return elements instanceof ListPack ? Encoding.LISTPACK : Encoding.QUICKLIST;
  }

  @Override
  public long sizeInBytes() {
    return MemoryEstimates.OBJECT + elements.sizeInBytes();
  }

  @Override
  public boolean isEmpty() {
    return size() == 0;
  }

  private void convertIfNeeded(final int newSize, final Bytes value) {
    if (elements instanceof ListPack && !limits.fitsCompact(newSize, value.length())) {
      elements = fill(new QuickList(), range(0, size()));
    }
  }

  private void rebuild(final List<Bytes> values) {
    elements = fill(elements instanceof ListPack ? new ListPack() : new QuickList(), values);
  }

  private static Sequence fill(final Sequence sequence, final List<Bytes> values) {
    for (final Bytes value : values) {
      sequence.insert(sequence.size(), value);
    }
    return sequence;
  }
}
