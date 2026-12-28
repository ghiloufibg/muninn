package io.github.ghiloufibg.muninn.store;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.core.exception.MuninnCommandException;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteOrder;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.SequencedSet;
import java.util.Set;

/**
 * Keeps byte strings outside the heap, where the garbage collector neither scans nor moves them. In
 * return each one must be freed explicitly.
 *
 * <p>Memory is reserved in regions, each cut into slots of one size. A region that empties can
 * serve any size again. Large strings get memory of their own. Confined to the execution thread.
 */
final class OffHeapMemory implements AutoCloseable {

  static final int REGION_BYTES = 1024 * 1024;
  static final int LARGEST_SLOT = REGION_BYTES / 8;

  private static final ValueLayout.OfLong BIG_ENDIAN_LONG =
      ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ByteOrder.BIG_ENDIAN);
  private static final int SMALLEST_SLOT = 64;
  private static final int SLOT_ALIGNMENT = 8;
  private static final int MAX_SPARE_REGIONS = 8;
  private static final List<Integer> SLOT_SIZES = slotSizes();

  /** A stored byte string. Reading it after it was freed fails, rather than returning garbage. */
  final class Block {
    private final int capacity;
    private int length;
    private Region region;
    private final int slot;

    private Block(final Region region, final int slot, final int length, final int capacity) {
      this.region = region;
      this.slot = slot;
      this.length = length;
      this.capacity = capacity;
    }

    /** Adds zeros to the end if there is room for them. */
    boolean growTo(final int newLength) {
      if (newLength > capacity) {
        return false;
      }
      length = newLength;
      return true;
    }

    int length() {
      return length;
    }

    /** Includes what is lost by rounding up to the slot size. */
    int reservedBytes() {
      return requireRegion().slotBytes;
    }

    Bytes read(final int from, final int to) {
      final byte[] copy = new byte[to - from];
      read(from, copy, copy.length);
      return Bytes.wrap(copy);
    }

    void read(final int from, final byte[] target, final int count) {
      MemorySegment.copy(
          requireRegion().memory, ValueLayout.JAVA_BYTE, position(from, count), target, 0, count);
    }

    byte byteAt(final int index) {
      return requireRegion().memory.get(ValueLayout.JAVA_BYTE, position(index, 1));
    }

    long longAt(final int index) {
      return requireRegion().memory.get(BIG_ENDIAN_LONG, position(index, Long.BYTES));
    }

    void setByte(final int index, final byte value) {
      requireRegion().memory.set(ValueLayout.JAVA_BYTE, position(index, 1), value);
    }

    void write(final int index, final Bytes content) {
      MemorySegment.copy(
          content.array(),
          0,
          requireRegion().memory,
          ValueLayout.JAVA_BYTE,
          position(index, content.length()),
          content.length());
    }

    /** Checked, as the memory next to this string belongs to others. */
    private long position(final int index, final int count) {
      Objects.checkFromIndexSize(index, count, length);
      return (long) slot * requireRegion().slotBytes + index;
    }

    void free() {
      final Region freed = requireRegion();
      region = null;
      release(freed, slot);
    }

    private Region requireRegion() {
      if (region == null) {
        throw new IllegalStateException("this value has already been freed");
      }
      return region;
    }
  }

  private static final class Region {
    private final Arena arena;
    private final MemorySegment memory;
    private int slotBytes;
    private int[] freeSlots;
    private int freeCount;

    private Region(final long bytes) {
      this.arena = Arena.ofShared();
      try {
        this.memory = arena.allocate(bytes);
      } catch (final OutOfMemoryError _) {
        arena.close();
        throw new MuninnCommandException("OOM", "the system has no memory left for this value");
      }
    }

    private void divideInto(final int newSlotBytes) {
      slotBytes = newSlotBytes;
      freeCount = (int) (memory.byteSize() / newSlotBytes);
      freeSlots = new int[freeCount];
      for (int i = 0; i < freeCount; i++) {
        freeSlots[i] = freeCount - 1 - i;
      }
    }

    private boolean isUnused() {
      return freeCount == freeSlots.length;
    }
  }

  /** For each slot size, the regions that have a free slot, oldest first to keep usage dense. */
  private final List<SequencedSet<Region>> available = new ArrayList<>();

  private final Deque<Region> spares = new ArrayDeque<>();
  private final Set<Region> all = new HashSet<>();
  private long reservedBytes;
  private long usedBytes;

  OffHeapMemory() {
    SLOT_SIZES.forEach(_ -> available.add(new LinkedHashSet<>()));
  }

  /** What was requested from the system. */
  long reservedBytes() {
    return reservedBytes;
  }

  /** What the stored strings take up. */
  long usedBytes() {
    return usedBytes;
  }

  /** Whatever follows the string itself must be zero, and is kept as room for it to grow. */
  Block store(final byte[] content, final int length) {
    final int capacity = content.length;
    final Region region;
    if (capacity > LARGEST_SLOT) {
      region = reserve(capacity);
      region.divideInto(capacity);
    } else {
      final int sizeClass = sizeClassOf(capacity);
      final SequencedSet<Region> candidates = available.get(sizeClass);
      if (candidates.isEmpty()) {
        final Region fresh = spares.isEmpty() ? reserve(REGION_BYTES) : spares.pop();
        fresh.divideInto(SLOT_SIZES.get(sizeClass));
        candidates.add(fresh);
      }
      region = candidates.getFirst();
      if (region.freeCount == 1) {
        candidates.remove(region);
      }
    }
    final int slot = region.freeSlots[--region.freeCount];
    MemorySegment.copy(
        content, 0, region.memory, ValueLayout.JAVA_BYTE, (long) slot * region.slotBytes, capacity);
    usedBytes += region.slotBytes;
    return new Block(region, slot, length, capacity);
  }

  @Override
  public void close() {
    all.forEach(region -> region.arena.close());
    all.clear();
  }

  private void release(final Region region, final int slot) {
    usedBytes -= region.slotBytes;
    region.freeSlots[region.freeCount++] = slot;
    if (region.slotBytes > LARGEST_SLOT) {
      giveBack(region);
      return;
    }
    final SequencedSet<Region> candidates = available.get(sizeClassOf(region.slotBytes));
    if (!region.isUnused()) {
      candidates.add(region);
      return;
    }
    candidates.remove(region);
    if (spares.size() < MAX_SPARE_REGIONS) {
      spares.push(region);
    } else {
      giveBack(region);
    }
  }

  private Region reserve(final int bytes) {
    final Region region = new Region(bytes);
    all.add(region);
    reservedBytes += bytes;
    return region;
  }

  private void giveBack(final Region region) {
    all.remove(region);
    reservedBytes -= region.memory.byteSize();
    region.arena.close();
  }

  private static int sizeClassOf(final int length) {
    final int position = Collections.binarySearch(SLOT_SIZES, length);
    return position >= 0 ? position : -position - 1;
  }

  /** Each size is a quarter larger than the one before, which bounds the waste per string. */
  private static List<Integer> slotSizes() {
    final List<Integer> sizes = new ArrayList<>();
    for (int size = SMALLEST_SLOT;
        size < LARGEST_SLOT;
        size = (size + size / 4 + SLOT_ALIGNMENT - 1) / SLOT_ALIGNMENT * SLOT_ALIGNMENT) {
      sizes.add(size);
    }
    sizes.add(LARGEST_SLOT);
    return List.copyOf(sizes);
  }
}
