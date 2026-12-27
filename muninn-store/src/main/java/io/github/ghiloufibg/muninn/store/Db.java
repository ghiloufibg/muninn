package io.github.ghiloufibg.muninn.store;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.core.exception.MuninnTypeException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Predicate;

/** One numbered database. Confined to the execution thread. */
public final class Db {

  public static final long ABSENT_VERSION = 0;

  private static final class Slot {
    private RedisValue value;
    private long version;
    private long accountedBytes;
  }

  private final int index;
  private final Keyspace keyspace;
  private final Dict<Slot> slots = new Dict<>();

  Db(final int index, final Keyspace keyspace) {
    this.index = index;
    this.keyspace = keyspace;
  }

  public int index() {
    return index;
  }

  public int size() {
    return slots.size();
  }

  public boolean contains(final Bytes key) {
    return liveSlot(key) != null;
  }

  public Optional<RedisValue> find(final Bytes key) {
    return Optional.ofNullable(liveSlot(key)).map(slot -> slot.value);
  }

  public <T extends RedisValue> Optional<T> find(final Bytes key, final Class<T> type) {
    final Slot slot = liveSlot(key);
    if (slot == null) {
      return Optional.empty();
    }
    if (!type.isInstance(slot.value)) {
      throw new MuninnTypeException();
    }
    return Optional.of(type.cast(slot.value));
  }

  /**
   * Stores a value, or records that a stored value was modified in place. Every write goes through
   * here so that versions and memory accounting stay correct. Empty collections are removed.
   */
  public void put(final Bytes key, final RedisValue value) {
    if (value.isEmpty()) {
      remove(key);
      return;
    }
    Slot slot = liveSlot(key);
    if (slot == null) {
      slot = new Slot();
      slots.put(key, slot);
    }
    final long bytes =
        MemoryEstimates.DICT_NODE
            + MemoryEstimates.OBJECT
            + MemoryEstimates.of(key)
            + value.sizeInBytes();
    keyspace.adjustUsedBytes(bytes - slot.accountedBytes);
    slot.accountedBytes = bytes;
    slot.value = value;
    slot.version = keyspace.nextVersion();
    keyspace.recordMutation();
  }

  public boolean remove(final Bytes key) {
    if (liveSlot(key) == null) {
      return false;
    }
    discard(key);
    keyspace.recordMutation();
    return true;
  }

  /** Moves a value to another key, replacing what is there. The source key must exist. */
  public void rename(final Bytes from, final Bytes to) {
    final RedisValue value = find(from).orElseThrow();
    if (from.equals(to)) {
      return;
    }
    remove(to);
    remove(from);
    put(to, value);
  }

  /** Changes on every write, and is {@link #ABSENT_VERSION} while the key does not exist. */
  public long versionOf(final Bytes key) {
    final Slot slot = liveSlot(key);
    return slot == null ? ABSENT_VERSION : slot.version;
  }

  public List<Bytes> keys(final Predicate<Bytes> filter) {
    final List<Bytes> matches = new ArrayList<>();
    slots.forEach(
        (key, slot) -> {
          if (filter.test(key)) {
            matches.add(key);
          }
        });
    return matches;
  }

  public Optional<Bytes> randomKey() {
    return Optional.ofNullable(slots.randomEntry(keyspace.random())).map(Dict.Entry::key);
  }

  public void clear() {
    if (slots.isEmpty()) {
      return;
    }
    slots.forEach((key, slot) -> keyspace.adjustUsedBytes(-slot.accountedBytes));
    slots.clear();
    keyspace.recordMutation();
  }

  private Slot liveSlot(final Bytes key) {
    return slots.get(key);
  }

  private void discard(final Bytes key) {
    keyspace.adjustUsedBytes(-slots.remove(key).accountedBytes);
  }
}
