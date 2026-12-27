package io.github.ghiloufibg.muninn.server;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.core.Numbers;
import io.github.ghiloufibg.muninn.core.exception.MuninnCommandException;
import io.github.ghiloufibg.muninn.protocol.Resp;
import io.github.ghiloufibg.muninn.protocol.command.ScanOptions;
import io.github.ghiloufibg.muninn.protocol.command.SortedSetCommand;
import io.github.ghiloufibg.muninn.store.Db;
import io.github.ghiloufibg.muninn.store.Keyspace;
import io.github.ghiloufibg.muninn.store.RSortedSet;
import io.github.ghiloufibg.muninn.store.ScoredMember;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;

final class SortedSetCommands {

  private final Keyspace keyspace;

  SortedSetCommands(final Keyspace keyspace) {
    this.keyspace = keyspace;
  }

  Resp execute(final Db db, final SortedSetCommand command) {
    return switch (command) {
      case SortedSetCommand.Scan scan -> scan(db, scan);
      case SortedSetCommand.Add add -> add(db, add);
      case SortedSetCommand.IncrBy incr -> incrementBy(db, incr);
      case SortedSetCommand.Remove remove -> remove(db, remove);
      case SortedSetCommand.Score score ->
          find(db, score.key())
              .map(set -> set.score(score.member()))
              .filter(OptionalDouble::isPresent)
              .map(value -> scoreReply(value.getAsDouble()))
              .orElse(Resp.NullReply.BULK);
      case SortedSetCommand.Rank rank -> rank(db, rank);
      case SortedSetCommand.Cardinality cardinality ->
          Resp.integer(find(db, cardinality.key()).map(RSortedSet::size).orElse(0));
      case SortedSetCommand.Count count ->
          Resp.integer(
              find(db, count.key())
                  .map(
                      set ->
                          Math.max(0, set.rangeEnd(count.range()) - set.rangeStart(count.range())))
                  .orElse(0));
      case SortedSetCommand.RangeByRank range ->
          entriesReply(select(db, range), range.withScores());
      case SortedSetCommand.RangeByScore range ->
          entriesReply(select(db, range), range.withScores());
      case SortedSetCommand.RangeInto into ->
          store(db, into.destination(), select(db, into.source()));
      case SortedSetCommand.RemoveByRank remove ->
          removeAll(
              db,
              remove.key(),
              select(
                  db,
                  new SortedSetCommand.RangeByRank(
                      remove.key(), remove.start(), remove.stop(), false, false)));
      case SortedSetCommand.RemoveByScore remove ->
          removeAll(
              db,
              remove.key(),
              select(
                  db,
                  new SortedSetCommand.RangeByScore(
                      remove.key(), remove.range(), false, false, SortedSetCommand.Limit.NONE)));
      case SortedSetCommand.Combine combine ->
          entriesReply(sorted(SortedSetAlgebra.combine(db, combine)), combine.withScores());
      case SortedSetCommand.CombineInto into ->
          store(db, into.destination(), sorted(SortedSetAlgebra.combine(db, into.source())));
      case SortedSetCommand.Scores scores -> scores(db, scores);
      case SortedSetCommand.Pop pop -> pop(db, pop);
    };
  }

  private Resp add(final Db db, final SortedSetCommand.Add command) {
    final RSortedSet set = findOrNew(db, command.key());
    int added = 0;
    int updated = 0;
    for (final SortedSetCommand.MemberScore entry : command.entries()) {
      final OptionalDouble current = set.score(entry.member());
      if (!isAllowed(command.options(), current, entry.score())) {
        continue;
      }
      if (set.put(entry.member(), entry.score())) {
        added++;
      } else if (current.getAsDouble() != entry.score()) {
        updated++;
      }
    }
    if (added + updated > 0) {
      db.put(command.key(), set);
    }
    return Resp.integer(command.options().countChanged() ? added + updated : added);
  }

  private static boolean isAllowed(
      final SortedSetCommand.AddOptions options, final OptionalDouble current, final double score) {
    if (current.isEmpty()) {
      return !options.onlyExisting();
    }
    return !options.onlyNew()
        && (!options.onlyGreater() || score > current.getAsDouble())
        && (!options.onlyLess() || score < current.getAsDouble());
  }

  private Resp incrementBy(final Db db, final SortedSetCommand.IncrBy command) {
    final RSortedSet set = findOrNew(db, command.key());
    final double result = set.score(command.member()).orElse(0) + command.delta();
    if (Double.isNaN(result)) {
      throw new MuninnCommandException("resulting score is not a number (NaN)");
    }
    set.put(command.member(), result);
    db.put(command.key(), set);
    return scoreReply(result);
  }

  private static Resp remove(final Db db, final SortedSetCommand.Remove command) {
    final Optional<RSortedSet> set = find(db, command.key());
    if (set.isEmpty()) {
      return Resp.integer(0);
    }
    final long removed = command.members().stream().filter(set.get()::remove).count();
    if (removed > 0) {
      db.put(command.key(), set.get());
    }
    return Resp.integer(removed);
  }

  private static Resp rank(final Db db, final SortedSetCommand.Rank command) {
    return find(db, command.key())
        .flatMap(
            set ->
                set.rank(command.member()).stream()
                    .mapToObj(rank -> command.reversed() ? set.size() - 1 - rank : rank)
                    .findFirst())
        .map(Resp::integer)
        .orElse(Resp.NullReply.BULK);
  }

  private static List<ScoredMember> select(final Db db, final SortedSetCommand.Range command) {
    return switch (command) {
      case SortedSetCommand.RangeByRank range -> rangeByRank(db, range);
      case SortedSetCommand.RangeByScore range -> rangeByScore(db, range);
    };
  }

  private Resp store(final Db db, final Bytes destination, final List<ScoredMember> entries) {
    final RSortedSet result = new RSortedSet(keyspace.encodingLimits(), keyspace.random());
    entries.forEach(entry -> result.put(entry.member(), entry.score()));
    db.replace(destination, result);
    return Resp.integer(result.size());
  }

  private static Resp removeAll(final Db db, final Bytes key, final List<ScoredMember> entries) {
    if (!entries.isEmpty()) {
      final RSortedSet set = find(db, key).orElseThrow();
      entries.forEach(entry -> set.remove(entry.member()));
      db.put(key, set);
    }
    return Resp.integer(entries.size());
  }

  private static List<ScoredMember> sorted(final Map<Bytes, Double> scores) {
    return scores.entrySet().stream()
        .map(entry -> new ScoredMember(entry.getKey(), entry.getValue()))
        .sorted()
        .toList();
  }

  private static Resp scores(final Db db, final SortedSetCommand.Scores command) {
    final Optional<RSortedSet> set = find(db, command.key());
    final List<Resp> replies = new ArrayList<>();
    for (final Bytes member : command.members()) {
      final OptionalDouble score = set.isEmpty() ? OptionalDouble.empty() : set.get().score(member);
      replies.add(score.isPresent() ? scoreReply(score.getAsDouble()) : Resp.NullReply.BULK);
    }
    return new Resp.ArrayReply(replies);
  }

  private static List<ScoredMember> rangeByRank(
      final Db db, final SortedSetCommand.RangeByRank command) {
    final Optional<RSortedSet> existing = find(db, command.key());
    if (existing.isEmpty()) {
      return List.of();
    }
    final RSortedSet set = existing.get();
    final IndexRange range = IndexRange.resolve(command.start(), command.stop(), set.size());
    return slice(set, range, command.reversed());
  }

  private static List<ScoredMember> rangeByScore(
      final Db db, final SortedSetCommand.RangeByScore command) {
    final Optional<RSortedSet> existing = find(db, command.key());
    if (existing.isEmpty() || command.limit().offset() < 0) {
      return List.of();
    }
    final RSortedSet set = existing.get();
    final int start = set.rangeStart(command.range());
    final int end = Math.max(start, set.rangeEnd(command.range()));
    final int skipped = (int) Math.min(command.limit().offset(), end - start);
    final int available = end - start - skipped;
    final int count =
        command.limit().count() < 0
            ? available
            : (int) Math.min(command.limit().count(), available);
    final int from = command.reversed() ? end - skipped - count : start + skipped;
    final List<ScoredMember> entries = set.range(from, from + count);
    return command.reversed() ? entries.reversed() : entries;
  }

  private static Resp pop(final Db db, final SortedSetCommand.Pop command) {
    final Optional<RSortedSet> existing = find(db, command.key());
    if (existing.isEmpty()) {
      return Resp.array();
    }
    final RSortedSet set = existing.get();
    final int count = Math.min(command.count().orElse(1), set.size());
    final List<ScoredMember> popped = slice(set, new IndexRange(0, count), command.highest());
    popped.forEach(entry -> set.remove(entry.member()));
    if (count > 0) {
      db.put(command.key(), set);
    }
    // Without a count, RESP3 also gets the only member and its score side by side.
    return command.count().isEmpty() && !popped.isEmpty()
        ? Resp.array(Resp.bulk(popped.getFirst().member()), scoreReply(popped.getFirst().score()))
        : entriesReply(popped, true);
  }

  /** Reads a range of ranks that, when reversed, count from the highest score. */
  private static List<ScoredMember> slice(
      final RSortedSet set, final IndexRange range, final boolean reversed) {
    return reversed
        ? set.range(set.size() - range.to(), set.size() - range.from()).reversed()
        : set.range(range.from(), range.to());
  }

  private static Resp entriesReply(final List<ScoredMember> entries, final boolean withScores) {
    final List<Resp> replies = new ArrayList<>();
    for (final ScoredMember entry : entries) {
      replies.add(Resp.bulk(entry.member()));
      if (withScores) {
        replies.add(scoreReply(entry.score()));
      }
    }
    return withScores ? new Resp.PairsReply(replies) : new Resp.ArrayReply(replies);
  }

  private static Resp scoreReply(final double score) {
    return new Resp.DoubleReply(score);
  }

  private RSortedSet findOrNew(final Db db, final Bytes key) {
    return find(db, key)
        .orElseGet(() -> new RSortedSet(keyspace.encodingLimits(), keyspace.random()));
  }

  private static Optional<RSortedSet> find(final Db db, final Bytes key) {
    return db.find(key, RSortedSet.class);
  }

  private static Resp scan(final Db db, final SortedSetCommand.Scan command) {
    final Optional<RSortedSet> found = db.find(command.key(), RSortedSet.class);
    if (found.isEmpty()) {
      return KeyCommands.scanReply(0, List.of());
    }
    final ScanOptions options = command.options();
    final List<Bytes> elements = new ArrayList<>();
    final long next =
        found
            .get()
            .scan(
                options.cursor(),
                options.count(),
                entry -> {
                  if (options.matches(entry.member())) {
                    elements.add(entry.member());
                    elements.add(Bytes.of(Numbers.format(entry.score())));
                  }
                });
    return KeyCommands.scanReply(next, elements);
  }
}
