package io.github.ghiloufibg.muninn.store;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.core.Numbers;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.OptionalLong;

/**
 * String value. Canonical integers are held as a long instead of their digits, and large strings
 * can be held outside the heap.
 *
 * <p>Bytes handed out never change afterwards. A string of some length gets a buffer of its own
 * when it is first changed, which further changes reuse until its bytes are asked for again.
 */
public final class RString implements RedisValue {

  public static final RString EMPTY = new RString(0, Bytes.EMPTY, null, null, 0);

  /** Shorter ones could be integers, and are cheap to copy. */
  private static final int SHORTEST_CHANGED_IN_PLACE = 64;

  /** Leaves room to grow by a quarter each time. */
  private static final int GROWTH_DIVISOR = 4;

  private static final int MAX_ROOM_TO_GROW = 1024 * 1024;
  private static final VarHandle LONG_IN_BYTES =
      MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.BIG_ENDIAN);

  private final long number;
  private final OffHeapMemory.Block block;
  private final int bufferedLength;
  private Bytes raw;
  // Never shared with anyone, and zero beyond the length.
  private byte[] buffer;

  private RString(
      final long number,
      final Bytes raw,
      final OffHeapMemory.Block block,
      final byte[] buffer,
      final int bufferedLength) {
    this.number = number;
    this.raw = raw;
    this.block = block;
    this.buffer = buffer;
    this.bufferedLength = bufferedLength;
  }

  public static RString of(final Bytes bytes) {
    final OptionalLong parsed = Numbers.parseLong(bytes);
    return parsed.isPresent() ? of(parsed.getAsLong()) : new RString(0, bytes, null, null, 0);
  }

  public static RString of(final long number) {
    return new RString(number, null, null, null, 0);
  }

  /** Takes over an array that nobody else uses, and that may be changed later. */
  public static RString owning(final byte[] content) {
    return new RString(0, null, null, content, content.length);
  }

  /**
   * Returns a string that starts with the same content, followed by zeros up to a minimum length,
   * and that may be changed. This one must not be used any more if that is another object.
   */
  RString editable(final int minimumLength) {
    final int current = length();
    final int needed = Math.max(current, minimumLength);
    if (block != null && current >= SHORTEST_CHANGED_IN_PLACE && block.growTo(needed)
        || buffer != null && needed == current) {
      return this;
    }
    if (buffer != null && needed <= buffer.length) {
      return new RString(0, null, null, buffer, needed);
    }
    // Having changed before makes it likely that there is more to come.
    final boolean keepsGrowing = buffer != null || block != null;
    final int room = keepsGrowing ? Math.min(current / GROWTH_DIVISOR, MAX_ROOM_TO_GROW) : 0;
    return new RString(0, null, null, copy(needed + room), needed);
  }

  boolean isShort() {
    return length() < SHORTEST_CHANGED_IN_PLACE;
  }

  /** Returns this value after it was changed in the way that it is best stored. */
  RString settled() {
    return buffer != null && isShort() ? of(bytes()) : this;
  }

  /** Returns this value, or a copy outside the heap if it is a string of at least this length. */
  RString moveOffHeap(final OffHeapMemory memory, final int minimumLength) {
    if (isInteger() || block != null || length() < minimumLength) {
      return this;
    }
    final byte[] content = buffer == null ? raw.array() : buffer;
    return new RString(0, null, memory.store(content, length()), null, 0);
  }

  public Bytes bytes() {
    if (block != null) {
      return block.read(0, block.length());
    }
    if (buffer != null) {
      raw =
          Bytes.wrap(
              bufferedLength == buffer.length ? buffer : Arrays.copyOf(buffer, bufferedLength));
      buffer = null;
    }
    return raw == null ? Bytes.of(number) : raw;
  }

  public int length() {
    if (block != null) {
      return block.length();
    }
    return buffer == null ? bytes().length() : bufferedLength;
  }

  public Bytes slice(final int from, final int to) {
    if (block != null) {
      return block.read(from, to);
    }
    return buffer == null
        ? bytes().slice(from, to)
        : Bytes.wrap(Arrays.copyOfRange(buffer, from, to));
  }

  /** Returns a copy of the content, cut off or filled up with zeros to the given length. */
  public byte[] copy(final int newLength) {
    if (block != null) {
      final byte[] copy = new byte[newLength];
      block.read(0, copy, Math.min(newLength, block.length()));
      return copy;
    }
    return Arrays.copyOf(buffer == null ? bytes().array() : buffer, newLength);
  }

  /** Copies some of the content to the start of an array. */
  public void read(final int from, final byte[] target, final int count) {
    if (block != null) {
      block.read(from, target, count);
    } else {
      System.arraycopy(buffer == null ? bytes().array() : buffer, from, target, 0, count);
    }
  }

  public byte byteAt(final int index) {
    if (block != null) {
      return block.byteAt(index);
    }
    return buffer == null ? bytes().byteAt(index) : buffer[index];
  }

  /** The eight bytes from an index on, of which the first is the most significant. */
  public long longAt(final int index) {
    return block == null
        ? (long) LONG_IN_BYTES.get(buffer == null ? bytes().array() : buffer, index)
        : block.longAt(index);
  }

  /** Only for a string that {@link Db#edit} returned. */
  public void setByte(final int index, final byte value) {
    if (block == null) {
      buffer[index] = value;
    } else {
      block.setByte(index, value);
    }
  }

  /** Only for a string that {@link Db#edit} returned. */
  public void write(final int index, final Bytes content) {
    if (block == null) {
      System.arraycopy(content.array(), 0, buffer, index, content.length());
    } else {
      block.write(index, content);
    }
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
    if (buffer != null) {
      return MemoryEstimates.OBJECT + MemoryEstimates.BYTES_OVERHEAD + (long) buffer.length;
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
    return raw == null && block == null && buffer == null;
  }
}
