package io.github.ghiloufibg.muninn.store;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.core.exception.MuninnTypeException;
import io.github.ghiloufibg.muninn.store.ChangeListener.Change;
import java.util.ArrayList;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.function.BiConsumer;
import java.util.function.Predicate;

/** One numbered database. Confined to the execution thread. */
public final class Db {

  public static final long ABSENT_VERSION = 0;

  private static final int MAX_RANDOM_KEY_ATTEMPTS = 10_000;
  private static final int EXPIRY_BYTES = MemoryEstimates.DICT_NODE + MemoryEstimates.OBJECT;

  private static final class Slot {
    private RedisValue value;
    private long version;
    private long accountedBytes;
    private long lastAccess;
  }

  private final int index;
  private final Keyspace keyspace;
  private final Dict<Slot> slots = new Dict<>();
  private final Dict<Long> expiries = new Dict<>();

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
    final Slot slot = liveSlot(key);
    if (slot == null) {
      return Optional.empty();
    }
    if (keyspace.noticesReads()) {
      slot.lastAccess = keyspace.nextAccessTick();
    }
    return Optional.of(slot.value);
  }

  /** The estimated size of a key and its value. */
  public OptionalLong sizeInBytes(final Bytes key) {
    final Slot slot = liveSlot(key);
    return slot == null ? OptionalLong.empty() : OptionalLong.of(slot.accountedBytes);
  }

  public <T extends RedisValue> Optional<T> find(final Bytes key, final Class<T> type) {
    final Optional<RedisValue> value = find(key);
    if (value.isPresent() && !type.isInstance(value.get())) {
      throw new MuninnTypeException();
    }
    return value.map(type::cast);
  }

  /**
   * Stores a value, or records that a stored value was modified in place. Every write goes through
   * here so that versions and memory accounting stay correct. Empty collections are removed. An
   * existing expiry is kept.
   */
  public void put(final Bytes key, final RedisValue value) {
    if (value.isEmpty()) {
      if (contains(key)) {
        notifyChange(key, Change.WRITTEN);
        remove(key);
      }
      return;
    }
    // Comes first because it can fail, and then nothing may have changed yet.
    final RedisValue stored = keyspace.place(value);
    Slot slot = liveSlot(key);
    if (slot == null) {
      slot = new Slot();
      slots.put(key, slot);
    }
    final long bytes =
        MemoryEstimates.DICT_NODE
            + MemoryEstimates.OBJECT
            + MemoryEstimates.of(key)
            + stored.sizeInBytes();
    keyspace.adjustUsedBytes(bytes - slot.accountedBytes);
    slot.accountedBytes = bytes;
    if (slot.value != null && slot.value != stored) {
      slot.value.release();
    }
    slot.value = stored;
    slot.version = keyspace.nextVersion();
    slot.lastAccess = keyspace.nextAccessTick();
    keyspace.recordMutation();
    notifyChange(key, Change.WRITTEN);
  }

  /**
   * Returns the string at a key, or an empty one, for changing it in place. Zeros are added up to
   * the given length. The caller must make its changes at once and then {@link #put} the string.
   */
  public RString edit(final Bytes key, final int minimumLength) {
    final RString editable = find(key, RString.class).orElse(RString.EMPTY).editable(minimumLength);
    // Finding a place can fail, which must not happen between changing and storing it.
    return editable.isShort() ? editable : (RString) keyspace.place(editable);
  }

  /** Stores a value as if the key were new, without its previous expiry. */
  public void replace(final Bytes key, final RedisValue value) {
    if (value.isEmpty()) {
      remove(key);
    } else {
      put(key, value);
      persist(key);
    }
  }

  public boolean remove(final Bytes key) {
    if (liveSlot(key) == null) {
      return false;
    }
    discard(key);
    keyspace.recordMutation();
    notifyChange(key, Change.REMOVED);
    return true;
  }

  /** Moves a value to another key, replacing what is there. The source key must exist. */
  public void rename(final Bytes from, final Bytes to) {
    if (!contains(from)) {
      throw new NoSuchElementException("the source key does not exist");
    }
    if (from.equals(to)) {
      return;
    }
    if (liveSlot(to) != null) {
      discard(to);
    }
    final OptionalLong expiry = expiryOf(from);
    clearExpiry(from);
    final Slot slot = slots.remove(from);
    final long growth = MemoryEstimates.of(to) - MemoryEstimates.of(from);
    slot.accountedBytes += growth;
    keyspace.adjustUsedBytes(growth);
    slot.version = keyspace.nextVersion();
    slot.lastAccess = keyspace.nextAccessTick();
    slots.put(to, slot);
    expiry.ifPresent(at -> setExpiry(to, at));
    keyspace.recordMutation();
    notifyChange(from, Change.RENAMED_FROM);
    notifyChange(to, Change.RENAMED_TO);
  }

  /**
   * Makes a key expire at an absolute time in epoch milliseconds, removing it at once if that time
   * has passed. Returns false if the key does not exist.
   */
  public boolean expireAt(final Bytes key, final long epochMillis) {
    final Slot slot = liveSlot(key);
    if (slot == null) {
      return false;
    }
    if (isDue(epochMillis)) {
      return remove(key);
    }
    setExpiry(key, epochMillis);
    slot.version = keyspace.nextVersion();
    keyspace.recordMutation();
    notifyChange(key, Change.EXPIRY_SET);
    return true;
  }

  /** Returns true if the key existed and had an expiry. */
  public boolean persist(final Bytes key) {
    final Slot slot = liveSlot(key);
    if (slot == null || !clearExpiry(key)) {
      return false;
    }
    slot.version = keyspace.nextVersion();
    keyspace.recordMutation();
    notifyChange(key, Change.EXPIRY_CLEARED);
    return true;
  }

  public OptionalLong expiryOf(final Bytes key) {
    final Long expiry = liveSlot(key) == null ? null : expiries.get(key);
    return expiry == null ? OptionalLong.empty() : OptionalLong.of(expiry);
  }

  public int expiryCount() {
    return expiries.size();
  }

  /** Samples random keys that have an expiry and removes the expired ones, returning how many. */
  int expireSample(final int sampleSize) {
    if (keyspace.expiryMode() != ExpiryMode.REMOVE) {
      return 0;
    }
    int expired = 0;
    for (int i = 0; i < sampleSize && !expiries.isEmpty(); i++) {
      final Dict.Entry<Long> candidate = expiries.randomEntry(keyspace.random());
      if (isDue(candidate.value())) {
        expire(candidate.key());
        expired++;
      }
    }
    return expired;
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
          if (!isExpired(key) && filter.test(key)) {
            matches.add(key);
          }
        });
    return matches;
  }

  @FunctionalInterface
  public interface EntryVisitor {
    void visit(Bytes key, RedisValue value, OptionalLong expiry);
  }

  /**
   * Visits every live key, and also expired ones that are only hidden, as whoever removes them has
   * yet to do so. The visitor must not modify this database.
   */
  public void forEach(final EntryVisitor visitor) {
    slots.forEach(
        (key, slot) -> {
          final Long expiry = expiries.isEmpty() ? null : expiries.get(key);
          if (expiry == null) {
            visitor.visit(key, slot.value, OptionalLong.empty());
          } else if (keyspace.expiryMode() != ExpiryMode.REMOVE || !isDue(expiry)) {
            visitor.visit(key, slot.value, OptionalLong.of(expiry));
          }
        });
  }

  /** Visits some live keys as described at {@link Dict#scan}. */
  public long scan(final long cursor, final int count, final BiConsumer<Bytes, RedisValue> action) {
    return slots.scan(
        cursor,
        count,
        (key, slot) -> {
          if (!isExpired(key)) {
            action.accept(key, slot.value);
          }
        });
  }

  public Optional<Bytes> randomKey() {
    // Expired keys that are merely hidden could be all there is, so this has to give up some time.
    for (int attempt = 0; attempt < MAX_RANDOM_KEY_ATTEMPTS && !slots.isEmpty(); attempt++) {
      final Bytes key = slots.randomEntry(keyspace.random()).key();
      if (liveSlot(key) != null) {
        return Optional.of(key);
      }
    }
    return Optional.empty();
  }

  public void clear() {
    if (slots.isEmpty()) {
      return;
    }
    slots.forEach(
        (_, slot) -> {
          keyspace.adjustUsedBytes(-slot.accountedBytes);
          slot.value.release();
        });
    keyspace.adjustUsedBytes(-(long) expiries.size() * EXPIRY_BYTES);
    slots.clear();
    expiries.clear();
    keyspace.recordMutation();
  }

  Optional<Evictor.Candidate> sampleForEviction(final EvictionPolicy policy) {
    final Bytes key;
    if (policy == EvictionPolicy.VOLATILE_TTL) {
      final Dict.Entry<Long> entry = expiries.randomEntry(keyspace.random());
      key = entry == null ? null : entry.key();
    } else {
      key = randomKey().orElse(null);
    }
    return Optional.ofNullable(key)
        .flatMap(chosen -> evictionRank(chosen, policy))
        .map(rank -> new Evictor.Candidate(this, key, rank));
  }

  /** Empty if the key no longer exists or the policy does not apply to it. */
  Optional<Long> evictionRank(final Bytes key, final EvictionPolicy policy) {
    final Slot slot = liveSlot(key);
    if (slot == null) {
      return Optional.empty();
    }
    return policy == EvictionPolicy.VOLATILE_TTL
        ? Optional.ofNullable(expiries.get(key))
        : Optional.of(slot.lastAccess);
  }

  void evict(final Bytes key) {
    discard(key);
    notifyChange(key, Change.EVICTED);
  }

  private void notifyChange(final Bytes key, final Change change) {
    keyspace.notifyChange(index, key, change);
  }

  private Slot liveSlot(final Bytes key) {
    if (isExpired(key)) {
      if (keyspace.expiryMode() == ExpiryMode.REMOVE) {
        expire(key);
      }
      return null;
    }
    return slots.get(key);
  }

  private boolean isExpired(final Bytes key) {
    final Long expiry = expiries.isEmpty() ? null : expiries.get(key);
    return expiry != null && isDue(expiry);
  }

  private boolean isDue(final long epochMillis) {
    return keyspace.expiryMode() != ExpiryMode.IGNORE && epochMillis <= keyspace.clock().millis();
  }

  private void expire(final Bytes key) {
    discard(key);
    notifyChange(key, Change.EXPIRED);
  }

  private void discard(final Bytes key) {
    clearExpiry(key);
    final Slot removed = slots.remove(key);
    keyspace.adjustUsedBytes(-removed.accountedBytes);
    removed.value.release();
  }

  private void setExpiry(final Bytes key, final long epochMillis) {
    if (expiries.put(key, epochMillis) == null) {
      keyspace.adjustUsedBytes(EXPIRY_BYTES);
    }
  }

  private boolean clearExpiry(final Bytes key) {
    if (expiries.isEmpty() || expiries.remove(key) == null) {
      return false;
    }
    keyspace.adjustUsedBytes(-EXPIRY_BYTES);
    return true;
  }
}
