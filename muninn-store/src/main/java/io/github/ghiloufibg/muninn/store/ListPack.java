package io.github.ghiloufibg.muninn.store;

import io.github.ghiloufibg.muninn.core.Bytes;
import java.util.Arrays;
import java.util.function.Consumer;

/**
 * Entries packed back to back in one array, each as a variable-length size followed by its bytes.
 * Every lookup is a linear scan, which for small collections is cheaper than chasing pointers and
 * avoids per-entry object headers.
 */
final class ListPack implements Sequence {

  private static final int INITIAL_CAPACITY = 32;

  private byte[] data = new byte[INITIAL_CAPACITY];
  private int used;
  private int count;

  @Override
  public int size() {
    return count;
  }

  int usedBytes() {
    return used;
  }

  @Override
  public Bytes get(final int index) {
    return read(offsetOf(index));
  }

  @Override
  public void insert(final int index, final Bytes value) {
    final int offset = offsetOf(index);
    replaceRegion(offset, 0, value);
    count++;
  }

  @Override
  public void set(final int index, final Bytes value) {
    final int offset = offsetOf(index);
    replaceRegion(offset, entryLength(offset), value);
  }

  @Override
  public Bytes remove(final int index) {
    final int offset = offsetOf(index);
    final Bytes removed = read(offset);
    final int length = entryLength(offset);
    System.arraycopy(data, offset + length, data, offset, used - offset - length);
    used -= length;
    count--;
    shrinkIfSparse();
    return removed;
  }

  void append(final Bytes value) {
    replaceRegion(used, 0, value);
    count++;
  }

  /** Finds a value among the indexes 0, step, 2 * step, ... and returns its index or -1. */
  int indexOf(final Bytes value, final int step) {
    int offset = 0;
    for (int index = 0; index < count; index++) {
      final int length = valueLength(offset);
      final int start = offset + headerLength(length);
      if (index % step == 0
          && length == value.length()
          && Arrays.equals(data, start, start + length, value.array(), 0, length)) {
        return index;
      }
      offset = start + length;
    }
    return -1;
  }

  @Override
  public void forEach(final int from, final int to, final Consumer<Bytes> action) {
    int offset = offsetOf(from);
    for (int index = from; index < to; index++) {
      action.accept(read(offset));
      offset += entryLength(offset);
    }
  }

  /** Moves the entries from {@code index} onwards into a new pack. */
  ListPack splitOff(final int index) {
    final int offset = offsetOf(index);
    final ListPack tail = new ListPack();
    tail.data = Arrays.copyOfRange(data, offset, Math.max(used, offset + INITIAL_CAPACITY));
    tail.used = used - offset;
    tail.count = count - index;
    used = offset;
    count = index;
    shrinkIfSparse();
    return tail;
  }

  @Override
  public long sizeInBytes() {
    return MemoryEstimates.OBJECT + MemoryEstimates.ARRAY_HEADER + data.length;
  }

  private int offsetOf(final int index) {
    if (index == count) {
      return used;
    }
    int offset = 0;
    for (int i = 0; i < index; i++) {
      offset += entryLength(offset);
    }
    return offset;
  }

  private Bytes read(final int offset) {
    final int length = valueLength(offset);
    final int start = offset + headerLength(length);
    return Bytes.wrap(Arrays.copyOfRange(data, start, start + length));
  }

  private int entryLength(final int offset) {
    final int length = valueLength(offset);
    return headerLength(length) + length;
  }

  // Sizes are stored 7 bits at a time, low bits first; a set high bit means another byte follows.
  private int valueLength(final int offset) {
    int position = offset;
    int length = 0;
    int shift = 0;
    byte current;
    do {
      current = data[position++];
      length |= (current & 0x7f) << shift;
      shift += 7;
    } while (current < 0);
    return length;
  }

  private static int headerLength(final int valueLength) {
    int bytes = 1;
    for (int rest = valueLength >>> 7; rest != 0; rest >>>= 7) {
      bytes++;
    }
    return bytes;
  }

  private void replaceRegion(final int offset, final int oldLength, final Bytes value) {
    final int newLength = headerLength(value.length()) + value.length();
    final int newUsed = Math.addExact(used - oldLength, newLength);
    if (newUsed > data.length) {
      data = Arrays.copyOf(data, Math.max(newUsed, data.length + (data.length >> 1)));
    }
    System.arraycopy(data, offset + oldLength, data, offset + newLength, used - offset - oldLength);
    used = newUsed;
    int position = offset;
    int rest = value.length();
    while (rest > 0x7f) {
      data[position++] = (byte) (rest | 0x80);
      rest >>>= 7;
    }
    data[position++] = (byte) rest;
    System.arraycopy(value.array(), 0, data, position, value.length());
  }

  private void shrinkIfSparse() {
    if (data.length > INITIAL_CAPACITY && used < data.length / 4) {
      data = Arrays.copyOf(data, Math.max(INITIAL_CAPACITY, used * 2));
    }
  }
}
