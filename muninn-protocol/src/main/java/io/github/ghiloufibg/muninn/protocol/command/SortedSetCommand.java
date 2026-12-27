package io.github.ghiloufibg.muninn.protocol.command;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.core.ScoreRange;
import java.util.List;
import java.util.OptionalInt;

public sealed interface SortedSetCommand extends Command {

  record MemberScore(Bytes member, double score) {}

  record AddOptions(
      boolean onlyNew,
      boolean onlyExisting,
      boolean onlyGreater,
      boolean onlyLess,
      boolean countChanged) {}

  /** A negative count means no limit. */
  record Limit(long offset, long count) {
    public static final Limit NONE = new Limit(0, -1);
  }

  record Add(Bytes key, AddOptions options, List<MemberScore> entries)
      implements SortedSetCommand, GrowsMemory {}

  record IncrBy(Bytes key, double delta, Bytes member) implements SortedSetCommand, GrowsMemory {}

  record Remove(Bytes key, List<Bytes> members) implements SortedSetCommand, ChangesData {}

  record Score(Bytes key, Bytes member) implements SortedSetCommand {}

  record Rank(Bytes key, Bytes member, boolean reversed) implements SortedSetCommand {}

  record Cardinality(Bytes key) implements SortedSetCommand {}

  record Count(Bytes key, ScoreRange range) implements SortedSetCommand {}

  record RangeByRank(Bytes key, long start, long stop, boolean reversed, boolean withScores)
      implements Range {}

  record RangeByScore(
      Bytes key, ScoreRange range, boolean reversed, boolean withScores, Limit limit)
      implements Range {}

  record Pop(Bytes key, boolean highest, OptionalInt count)
      implements SortedSetCommand, ChangesData {}

  record Scan(Bytes key, ScanOptions options) implements SortedSetCommand {}

  enum Aggregate {
    SUM,
    MIN,
    MAX
  }

  /** Has one weight per key. */
  record Combine(
      SetCommand.Operation operation,
      List<Bytes> keys,
      List<Double> weights,
      Aggregate aggregate,
      boolean withScores)
      implements SortedSetCommand {}

  record CombineInto(Bytes destination, Combine source) implements SortedSetCommand, GrowsMemory {}

  /** Commands that select a part of one sorted set. */
  sealed interface Range extends SortedSetCommand permits RangeByRank, RangeByScore {}

  record RangeInto(Bytes destination, Range source) implements SortedSetCommand, GrowsMemory {}

  record RemoveByRank(Bytes key, long start, long stop) implements SortedSetCommand, ChangesData {}

  record RemoveByScore(Bytes key, ScoreRange range) implements SortedSetCommand, ChangesData {}

  record Scores(Bytes key, List<Bytes> members) implements SortedSetCommand {}
}
