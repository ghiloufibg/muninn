package io.github.ghiloufibg.muninn.store;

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

  private long usedBytes;
  private long lastVersion;
  private long mutations;

  public Keyspace(
      final int databaseCount,
      final EncodingLimits encodingLimits,
      final InstantSource clock,
      final RandomGenerator random) {
    this.encodingLimits = encodingLimits;
    this.clock = clock;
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

  void adjustUsedBytes(final long delta) {
    usedBytes += delta;
  }

  long nextVersion() {
    return ++lastVersion;
  }

  void recordMutation() {
    mutations++;
  }
}
