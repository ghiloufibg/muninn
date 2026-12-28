package io.github.ghiloufibg.muninn.store;

import io.github.ghiloufibg.muninn.core.Bytes;
import java.time.Instant;
import java.time.InstantSource;
import java.util.List;
import java.util.random.RandomGenerator;
import java.util.stream.IntStream;

/** All databases plus the counters they share. Confined to the execution thread. */
public final class Keyspace implements AutoCloseable {

  private final EncodingLimits encodingLimits;
  private final InstantSource clock;
  private final RandomGenerator random;
  private final List<Db> databases;

  private final OffHeapMemory offHeap = new OffHeapMemory();
  private int offHeapMinimumLength = Integer.MAX_VALUE;
  private ChangeListener listener = (_, _, _) -> {};
  private Instant frozenTime;
  private ExpiryMode expiryMode = ExpiryMode.REMOVE;
  private boolean expiryHeld;
  private boolean noticesReads = true;
  private long usedBytes;
  private long lastVersion;
  private long mutations;
  private long accessTick;

  public Keyspace(
      final int databaseCount,
      final EncodingLimits encodingLimits,
      final InstantSource clock,
      final RandomGenerator random) {
    this.encodingLimits = encodingLimits;
    this.clock = () -> frozenTime == null ? clock.instant() : frozenTime;
    this.random = random;
    this.databases =
        IntStream.range(0, databaseCount).mapToObj(index -> new Db(index, this)).toList();
  }

  public Db db(final int index) {
    return databases.get(index);
  }

  public List<Db> databases() {
    return databases;
  }

  public EncodingLimits encodingLimits() {
    return encodingLimits;
  }

  public InstantSource clock() {
    return clock;
  }

  /**
   * Runs an action during which time stands still. Otherwise a key could expire between two steps
   * of one command, leaving it half done.
   */
  public void atOneInstant(final Runnable action) {
    frozenTime = clock.instant();
    try {
      action.run();
    } finally {
      frozenTime = null;
    }
  }

  public RandomGenerator random() {
    return random;
  }

  public long usedBytes() {
    return usedBytes;
  }

  /** Counts changes requested by commands, so callers can tell whether a command changed data. */
  public long mutations() {
    return mutations;
  }

  /** Applies to strings of at least this length that are written from here on. */
  public void storeOffHeap(final int minimumLength) {
    offHeapMinimumLength = minimumLength;
  }

  /** Memory outside the heap that stored strings take up. */
  public long offHeapUsedBytes() {
    return offHeap.usedBytes();
  }

  /** Memory outside the heap that was requested from the system. */
  public long offHeapReservedBytes() {
    return offHeap.reservedBytes();
  }

  /** Returns an independent value with the same content. */
  public RedisValue copyOf(final RedisValue original) {
    return switch (original) {
      case RString string -> RString.of(string.bytes());
      case RList list -> {
        final RList copy = new RList(encodingLimits);
        list.range(0, list.size()).forEach(copy::addLast);
        yield copy;
      }
      case RHash hash -> {
        final RHash copy = new RHash(encodingLimits);
        hash.forEach(copy::put);
        yield copy;
      }
      case RSet set -> {
        final RSet copy = new RSet(encodingLimits);
        set.forEach(copy::add);
        yield copy;
      }
      case RStream stream -> stream.copy();
      case RSortedSet set -> {
        final RSortedSet copy = new RSortedSet(encodingLimits, random);
        set.range(0, set.size()).forEach(entry -> copy.put(entry.member(), entry.score()));
        yield copy;
      }
    };
  }

  /** Decides where a value that is about to be stored lives. */
  RedisValue place(final RedisValue value) {
    return value instanceof RString string
        ? string.settled().moveOffHeap(offHeap, offHeapMinimumLength)
        : value;
  }

  /** Frees the memory outside the heap. The keyspace must not be used afterwards. */
  @Override
  public void close() {
    offHeap.close();
  }

  public void onChange(final ChangeListener newListener) {
    listener = newListener;
  }

  public void setExpiryMode(final ExpiryMode mode) {
    expiryMode = mode;
  }

  /** While held, keys that expire are hidden instead of removed. */
  public void holdExpiry(final boolean held) {
    expiryHeld = held;
  }

  ExpiryMode expiryMode() {
    return expiryHeld && expiryMode == ExpiryMode.REMOVE ? ExpiryMode.HIDE : expiryMode;
  }

  void notifyChange(final int database, final Bytes key, final ChangeListener.Change change) {
    listener.onChange(database, key, change);
  }

  void adjustUsedBytes(final long delta) {
    usedBytes += delta;
  }

  long nextVersion() {
    return ++lastVersion;
  }

  /** Whether reading a key makes it less likely to be evicted. */
  public void noticeReads(final boolean noticed) {
    noticesReads = noticed;
  }

  boolean noticesReads() {
    return noticesReads;
  }

  /** A logical clock for LRU: unlike wall time, no two accesses share a value. */
  long nextAccessTick() {
    return ++accessTick;
  }

  void recordMutation() {
    mutations++;
  }
}
