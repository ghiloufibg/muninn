package io.github.ghiloufibg.muninn.store;

import io.github.ghiloufibg.muninn.core.Bytes;
import java.time.Instant;
import java.time.InstantSource;
import java.util.List;
import java.util.random.RandomGenerator;
import java.util.stream.IntStream;

/** All databases plus the counters they share. Confined to the execution thread. */
public final class Keyspace {

  private final EncodingLimits encodingLimits;
  private final InstantSource clock;
  private final RandomGenerator random;
  private final List<Db> databases;

  private RemovalListener removalListener = (_, _, _) -> {};
  private WriteListener writeListener = (_, _) -> {};
  private Instant frozenTime;
  private boolean expirySuspended;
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

  public void onRemoval(final RemovalListener listener) {
    removalListener = listener;
  }

  public void onWrite(final WriteListener listener) {
    writeListener = listener;
  }

  /**
   * While suspended, expired keys stay visible. Replaying a log needs this: a command logged before
   * a key expired must still find that key, although its expiry has passed since.
   */
  public void suspendExpiry(final boolean suspended) {
    expirySuspended = suspended;
  }

  boolean isExpirySuspended() {
    return expirySuspended;
  }

  void notifyRemoval(final int database, final Bytes key, final RemovalListener.Reason reason) {
    removalListener.onRemoval(database, key, reason);
  }

  void notifyWrite(final int database, final Bytes key) {
    writeListener.onWrite(database, key);
  }

  void adjustUsedBytes(final long delta) {
    usedBytes += delta;
  }

  long nextVersion() {
    return ++lastVersion;
  }

  /** A logical clock for LRU: unlike wall time, no two accesses share a value. */
  long nextAccessTick() {
    return ++accessTick;
  }

  void recordMutation() {
    mutations++;
  }
}
