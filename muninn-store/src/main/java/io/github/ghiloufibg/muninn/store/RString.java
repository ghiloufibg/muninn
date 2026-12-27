package io.github.ghiloufibg.muninn.store;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.core.Numbers;
import java.util.OptionalLong;

/**
 * Immutable string value. Canonical integers are held as a long instead of their digits, and large
 * strings can be held outside the heap.
 */
public final class RString implements RedisValue {

  private final long number;
  private final Bytes raw;
  private final OffHeapMemory.Block block;

  private RString(final long number, final Bytes raw, final OffHeapMemory.Block block) {
    this.number = number;
    this.raw = raw;
    this.block = block;
  }

  public static RString of(final Bytes bytes) {
    final OptionalLong parsed = Numbers.parseLong(bytes);
    return parsed.isPresent() ? of(parsed.getAsLong()) : new RString(0, bytes, null);
  }

  public static RString of(final long number) {
    return new RString(number, null, null);
  }

  /** Returns this value, or a copy outside the heap if it is a string of at least this length. */
  RString moveOffHeap(final OffHeapMemory memory, final int minimumLength) {
    return raw != null && raw.length() >= minimumLength
        ? new RString(0, null, memory.store(raw))
        : this;
  }

  public Bytes bytes() {
    if (block != null) {
      return block.read(0, block.length());
    }
    return raw == null ? Bytes.of(number) : raw;
  }

  public int length() {
    return block == null ? bytes().length() : block.length();
  }

  public Bytes slice(final int from, final int to) {
    return block == null ? bytes().slice(from, to) : block.read(from, to);
  }

  public OptionalLong asLong() {
    return isInteger() ? OptionalLong.of(number) : OptionalLong.empty();
  }

  @Override
  public ValueType type() {
    return ValueType.STRING;
  }

  @Override
  public Encoding encoding() {
    return isInteger() ? Encoding.INT : Encoding.RAW;
  }

  @Override
  public long sizeInBytes() {
    if (block != null) {
      return 2 * MemoryEstimates.OBJECT + (long) block.reservedBytes();
    }
    return MemoryEstimates.OBJECT + (raw == null ? 0 : MemoryEstimates.of(raw));
  }

  @Override
  public boolean isEmpty() {
    return false;
  }

  @Override
  public void release() {
    if (block != null) {
      block.free();
    }
  }

  private boolean isInteger() {
    return raw == null && block == null;
  }
}
