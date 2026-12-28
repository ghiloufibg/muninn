package io.github.ghiloufibg.muninn.store;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.core.Numbers;
import io.github.ghiloufibg.muninn.core.StreamId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.function.Predicate;

/**
 * An append-only log of entries, kept in blocks that are each a single listpack. Unlike other
 * collections, a stream remains when its last entry is removed.
 */
public final class RStream implements RedisValue {

  private static final int MAX_BLOCK_ENTRIES = 100;
  private static final int MAX_BLOCK_BYTES = 4_096;

  /**
   * Entries follow one another as millis relative to the first entry, sequence, number of fields
   * and then the fields.
   */
  private static final class Block {
    private final ListPack pack = new ListPack();
    private final long baseMillis;
    private StreamId last;
    private int entries;

    private Block(final long baseMillis) {
      this.baseMillis = baseMillis;
    }

    private void append(final StreamId id, final List<Bytes> fields) {
      pack.append(Bytes.of(id.millis() - baseMillis));
      pack.append(Bytes.of(id.sequence()));
      pack.append(Bytes.of(fields.size()));
      fields.forEach(pack::append);
      last = id;
      entries++;
    }

    private List<StreamEntry> decode() {
      final List<Bytes> raw = new ArrayList<>(pack.size());
      pack.forEach(0, pack.size(), raw::add);
      final List<StreamEntry> decoded = new ArrayList<>(entries);
      int position = 0;
      while (position < raw.size()) {
        final StreamId id =
            new StreamId(baseMillis + number(raw.get(position)), number(raw.get(position + 1)));
        final int start = position + 3;
        position = start + (int) number(raw.get(position + 2));
        decoded.add(new StreamEntry(id, List.copyOf(raw.subList(start, position))));
      }
      return decoded;
    }

    private static long number(final Bytes text) {
      return Numbers.parseLong(text).orElseThrow();
    }

    private boolean isFull() {
      return entries >= MAX_BLOCK_ENTRIES || pack.usedBytes() >= MAX_BLOCK_BYTES;
    }

    private long sizeInBytes() {
      return MemoryEstimates.DICT_NODE + 2 * MemoryEstimates.OBJECT + pack.sizeInBytes();
    }
  }

  /** By the ID of each block's first entry. */
  private final NavigableMap<StreamId, Block> blocks = new TreeMap<>();

  private final SortedMap<Bytes, StreamGroup> groups = new TreeMap<>();
  private long blockBytes;
  private int size;
  private StreamId lastId = StreamId.MIN;
  private StreamId maxDeletedId = StreamId.MIN;
  private long entriesAdded;

  public int size() {
    return size;
  }

  /** The greatest ID ever added, even if that entry is gone. */
  public StreamId lastId() {
    return lastId;
  }

  public StreamId maxDeletedId() {
    return maxDeletedId;
  }

  /** Counts entries that are gone as well. */
  public long entriesAdded() {
    return entriesAdded;
  }

  public int blockCount() {
    return blocks.size();
  }

  /** The ID must be greater than the last one. */
  public void append(final StreamId id, final List<Bytes> fields) {
    if (id.compareTo(lastId) <= 0) {
      throw new IllegalArgumentException(id + " does not come after " + lastId);
    }
    Block block = blocks.isEmpty() ? null : blocks.lastEntry().getValue();
    if (block == null || block.isFull()) {
      block = new Block(id.millis());
      blocks.put(id, block);
    } else {
      blockBytes -= block.sizeInBytes();
    }
    block.append(id, fields);
    blockBytes += block.sizeInBytes();
    size++;
    entriesAdded++;
    lastId = id;
  }

  public void setHistory(
      final StreamId newLastId, final long newEntriesAdded, final StreamId newMaxDeletedId) {
    lastId = newLastId;
    entriesAdded = newEntriesAdded;
    maxDeletedId = newMaxDeletedId;
  }

  public Optional<StreamEntry> first() {
    return edge(false);
  }

  public Optional<StreamEntry> last() {
    return edge(true);
  }

  /** Finds entries, without decoding a block again as long as the next ID is in it as well. */
  public final class Lookup {
    private Block decodedBlock;
    private List<StreamEntry> decoded = List.of();

    private Lookup() {}

    public Optional<StreamEntry> find(final StreamId id) {
      final Map.Entry<StreamId, Block> holder = blocks.floorEntry(id);
      if (holder == null) {
        return Optional.empty();
      }
      if (holder.getValue() != decodedBlock) {
        decodedBlock = holder.getValue();
        decoded = decodedBlock.decode();
      }
      final int index =
          Collections.binarySearch(
              decoded, new StreamEntry(id, List.of()), Comparator.comparing(StreamEntry::id));
      return index < 0 ? Optional.empty() : Optional.of(decoded.get(index));
    }
  }

  /** The result is outdated as soon as an entry is added or removed. */
  public Lookup lookup() {
    return new Lookup();
  }

  /** Returns the entries between two IDs, both included. */
  public List<StreamEntry> range(
      final StreamId from, final StreamId to, final long limit, final boolean reversed) {
    final List<StreamEntry> found = new ArrayList<>();
    if (from.compareTo(to) > 0 || limit <= 0) {
      return found;
    }
    final StreamId start = Optional.ofNullable(blocks.floorKey(from)).orElse(from);
    final NavigableMap<StreamId, Block> candidates = blocks.subMap(start, true, to, true);
    final Predicate<StreamEntry> inRange =
        entry -> entry.id().compareTo(from) >= 0 && entry.id().compareTo(to) <= 0;
    for (final Block block : (reversed ? candidates.descendingMap() : candidates).values()) {
      final List<StreamEntry> entries = block.decode();
      for (final StreamEntry entry : reversed ? entries.reversed() : entries) {
        if (inRange.test(entry)) {
          found.add(entry);
          if (found.size() == limit) {
            return found;
          }
        }
      }
    }
    return found;
  }

  public boolean remove(final StreamId id) {
    final Map.Entry<StreamId, Block> holder = blocks.floorEntry(id);
    if (holder == null) {
      return false;
    }
    final List<StreamEntry> remaining = holder.getValue().decode();
    if (!remaining.removeIf(entry -> entry.id().equals(id))) {
      return false;
    }
    replace(holder.getKey(), remaining);
    if (id.compareTo(maxDeletedId) > 0) {
      maxDeletedId = id;
    }
    return true;
  }

  /**
   * Removes the oldest entries until no more than the given number is left.
   *
   * @param wholeBlocksOnly stops early rather than taking a block apart
   * @param limit how many entries to remove at most, or zero for any number
   */
  public long trimToSize(final long maxSize, final boolean wholeBlocksOnly, final long limit) {
    if (size <= maxSize) {
      return 0;
    }
    return trim(
        block -> size - block.entries >= maxSize,
        (_, index) -> size - index > maxSize,
        wholeBlocksOnly,
        limit);
  }

  /** Works like {@link #trimToSize}, but removes the entries before an ID. */
  public long trimBefore(final StreamId minId, final boolean wholeBlocksOnly, final long limit) {
    if (blocks.isEmpty() || minId.compareTo(blocks.firstKey()) <= 0) {
      return 0;
    }
    return trim(
        block -> block.last.compareTo(minId) < 0,
        (entry, _) -> entry.id().compareTo(minId) < 0,
        wholeBlocksOnly,
        limit);
  }

  public Optional<StreamGroup> group(final Bytes name) {
    return Optional.ofNullable(groups.get(name));
  }

  public SortedMap<Bytes, StreamGroup> groups() {
    return Collections.unmodifiableSortedMap(groups);
  }

  /** Returns false if there is already a group of that name. */
  public boolean addGroup(final Bytes name, final StreamGroup group) {
    return groups.putIfAbsent(name, group) == null;
  }

  public boolean removeGroup(final Bytes name) {
    return groups.remove(name) != null;
  }

  /** Tells whether a reader that got as far as an ID has missed nothing and will miss nothing. */
  public boolean isContinuousFrom(final StreamId id) {
    return size > 0 && id.compareTo(blocks.firstKey()) >= 0 && !hasGapsFrom(id);
  }

  /** Tells whether an entry was deleted at or after an ID, and older ones remain. */
  private boolean hasGapsFrom(final StreamId id) {
    return size > 0
        && maxDeletedId.compareTo(blocks.firstKey()) >= 0
        && id.compareTo(maxDeletedId) <= 0;
  }

  /** How many entries come after the last one that a group received, if that can be told. */
  public OptionalLong lag(final StreamGroup group) {
    if (size == 0) {
      return OptionalLong.of(0);
    }
    final StreamId firstId = blocks.firstKey();
    if (group.lastDelivered().compareTo(firstId) < 0 && maxDeletedId.compareTo(firstId) < 0) {
      return OptionalLong.of(size);
    }
    final OptionalLong read =
        group.entriesRead().isPresent() && !hasGapsFrom(group.lastDelivered())
            ? group.entriesRead()
            : countAddedUpTo(group.lastDelivered());
    return read.isPresent()
        ? OptionalLong.of(entriesAdded - read.getAsLong())
        : OptionalLong.empty();
  }

  /** How many entries were ever added up to and including an ID, if that can be told. */
  public OptionalLong countAddedUpTo(final StreamId id) {
    if (entriesAdded == 0) {
      return OptionalLong.of(0);
    }
    final int comparedToLast = id.compareTo(lastId);
    if (comparedToLast == 0 || size == 0 && comparedToLast < 0) {
      return OptionalLong.of(entriesAdded);
    }
    if (comparedToLast > 0 || size == 0) {
      return OptionalLong.empty();
    }
    final StreamId firstId = blocks.firstKey();
    if (maxDeletedId.equals(StreamId.MIN) || maxDeletedId.compareTo(firstId) < 0) {
      final int comparedToFirst = id.compareTo(firstId);
      if (comparedToFirst < 0) {
        return OptionalLong.of(entriesAdded - size);
      }
      if (comparedToFirst == 0) {
        return OptionalLong.of(entriesAdded - size + 1);
      }
    }
    return OptionalLong.empty();
  }

  RStream copy() {
    final RStream copy = new RStream();
    range(StreamId.MIN, StreamId.MAX, Long.MAX_VALUE, false)
        .forEach(entry -> copy.append(entry.id(), entry.fields()));
    copy.setHistory(lastId, entriesAdded, maxDeletedId);
    groups.forEach((name, group) -> copy.addGroup(name, group.copy()));
    return copy;
  }

  @Override
  public ValueType type() {
    return ValueType.STREAM;
  }

  @Override
  public Encoding encoding() {
    return Encoding.STREAM;
  }

  @Override
  public long sizeInBytes() {
    long bytes = 3 * MemoryEstimates.OBJECT + blockBytes;
    for (final Map.Entry<Bytes, StreamGroup> group : groups.entrySet()) {
      bytes += MemoryEstimates.of(group.getKey()) + group.getValue().sizeInBytes();
    }
    return bytes;
  }

  @Override
  public boolean isEmpty() {
    return false;
  }

  private Optional<StreamEntry> edge(final boolean last) {
    return range(StreamId.MIN, StreamId.MAX, 1, last).stream().findFirst();
  }

  @FunctionalInterface
  private interface EntryTest {
    boolean isObsolete(StreamEntry entry, int index);
  }

  private long trim(
      final Predicate<Block> wholeBlock,
      final EntryTest singleEntry,
      final boolean wholeBlocksOnly,
      final long limit) {
    long removed = 0;
    while (!blocks.isEmpty()) {
      final Map.Entry<StreamId, Block> oldest = blocks.firstEntry();
      final Block block = oldest.getValue();
      if (limit > 0 && removed + block.entries > limit) {
        return removed;
      }
      if (wholeBlock.test(block)) {
        removed += block.entries;
        replace(oldest.getKey(), List.of());
        continue;
      }
      if (wholeBlocksOnly) {
        return removed;
      }
      final List<StreamEntry> entries = block.decode();
      int obsolete = 0;
      while (obsolete < entries.size() && singleEntry.isObsolete(entries.get(obsolete), obsolete)) {
        obsolete++;
      }
      if (obsolete > 0) {
        replace(oldest.getKey(), entries.subList(obsolete, entries.size()));
      }
      return removed + obsolete;
    }
    return removed;
  }

  /** Rebuilds a block with fewer entries, or drops it if there are none. */
  private void replace(final StreamId key, final List<StreamEntry> entries) {
    final Block old = blocks.remove(key);
    size += entries.size() - old.entries;
    blockBytes -= old.sizeInBytes();
    if (entries.isEmpty()) {
      return;
    }
    final Block block = new Block(entries.getFirst().id().millis());
    entries.forEach(entry -> block.append(entry.id(), entry.fields()));
    blocks.put(entries.getFirst().id(), block);
    blockBytes += block.sizeInBytes();
  }
}
