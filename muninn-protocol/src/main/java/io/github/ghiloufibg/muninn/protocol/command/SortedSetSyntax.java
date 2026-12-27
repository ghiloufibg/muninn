package io.github.ghiloufibg.muninn.protocol.command;

import static io.github.ghiloufibg.muninn.protocol.command.Arguments.integer;
import static io.github.ghiloufibg.muninn.protocol.command.CommandTable.UNLIMITED;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.core.Numbers;
import io.github.ghiloufibg.muninn.core.ScoreRange;
import io.github.ghiloufibg.muninn.core.exception.MuninnCommandException;
import io.github.ghiloufibg.muninn.protocol.command.SetCommand.Operation;
import io.github.ghiloufibg.muninn.protocol.command.SortedSetCommand.AddOptions;
import io.github.ghiloufibg.muninn.protocol.command.SortedSetCommand.Aggregate;
import io.github.ghiloufibg.muninn.protocol.command.SortedSetCommand.Limit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

final class SortedSetSyntax {

  private enum AddFlag {
    NX,
    XX,
    GT,
    LT,
    CH
  }

  private SortedSetSyntax() {}

  static void define(final CommandTable table) {
    defineCombinations(table);
    table.define(
        "ZMSCORE",
        2,
        UNLIMITED,
        args -> new SortedSetCommand.Scores(args.get(0), args.subList(1, args.size())));
    table.define(
        "ZREMRANGEBYRANK",
        3,
        args ->
            new SortedSetCommand.RemoveByRank(
                args.get(0), integer(args.get(1)), integer(args.get(2))));
    table.define(
        "ZREMRANGEBYSCORE",
        3,
        args ->
            new SortedSetCommand.RemoveByScore(args.get(0), scoreRange(args.get(1), args.get(2))));
    table.define("ZRANGESTORE", 4, UNLIMITED, SortedSetSyntax::rangeInto);
    table.define(
        "ZSCAN",
        2,
        UNLIMITED,
        args ->
            new SortedSetCommand.Scan(
                args.get(0), ScanOptions.parse(args.subList(1, args.size()), false)));
    table.define("ZADD", 3, UNLIMITED, SortedSetSyntax::add);
    table.define(
        "ZINCRBY",
        3,
        args ->
            new SortedSetCommand.IncrBy(args.get(0), Arguments.score(args.get(1)), args.get(2)));
    table.define(
        "ZREM",
        2,
        UNLIMITED,
        args -> new SortedSetCommand.Remove(args.get(0), args.subList(1, args.size())));
    table.define("ZSCORE", 2, args -> new SortedSetCommand.Score(args.get(0), args.get(1)));
    table.define("ZRANK", 2, args -> new SortedSetCommand.Rank(args.get(0), args.get(1), false));
    table.define("ZREVRANK", 2, args -> new SortedSetCommand.Rank(args.get(0), args.get(1), true));
    table.define("ZCARD", 1, args -> new SortedSetCommand.Cardinality(args.get(0)));
    table.define(
        "ZCOUNT",
        3,
        args -> new SortedSetCommand.Count(args.get(0), scoreRange(args.get(1), args.get(2))));
    table.define("ZRANGE", 3, UNLIMITED, args -> range(args, new RangeOptions(false, false, true)));
    table.define("ZREVRANGE", 3, 4, args -> range(args, new RangeOptions(true, false, false)));
    table.define(
        "ZRANGEBYSCORE", 3, UNLIMITED, args -> range(args, new RangeOptions(false, true, false)));
    table.define(
        "ZREVRANGEBYSCORE", 3, UNLIMITED, args -> range(args, new RangeOptions(true, true, false)));
    table.define("ZPOPMIN", 1, 2, args -> pop(args, false));
    table.define("ZPOPMAX", 1, 2, args -> pop(args, true));
  }

  private static Command pop(final List<Bytes> args, final boolean highest) {
    return new SortedSetCommand.Pop(args.get(0), highest, Arguments.optionalCount(args, 1));
  }

  private static Command add(final List<Bytes> args) {
    final Set<AddFlag> flags = EnumSet.noneOf(AddFlag.class);
    int position = 1;
    while (position < args.size() && isAddFlag(args.get(position))) {
      flags.add(AddFlag.valueOf(Arguments.keyword(args.get(position++))));
    }
    final int remaining = args.size() - position;
    if (remaining == 0 || remaining % 2 != 0) {
      throw Arguments.syntaxError();
    }
    checkCompatible(flags);
    final List<SortedSetCommand.MemberScore> entries = new ArrayList<>(remaining / 2);
    for (int i = position; i < args.size(); i += 2) {
      entries.add(new SortedSetCommand.MemberScore(args.get(i + 1), Arguments.score(args.get(i))));
    }
    return new SortedSetCommand.Add(
        args.get(0),
        new AddOptions(
            flags.contains(AddFlag.NX),
            flags.contains(AddFlag.XX),
            flags.contains(AddFlag.GT),
            flags.contains(AddFlag.LT),
            flags.contains(AddFlag.CH)),
        entries);
  }

  private static boolean isAddFlag(final Bytes argument) {
    final String keyword = Arguments.keyword(argument);
    return EnumSet.allOf(AddFlag.class).stream().anyMatch(flag -> flag.name().equals(keyword));
  }

  private static void checkCompatible(final Set<AddFlag> flags) {
    if (flags.contains(AddFlag.NX) && flags.contains(AddFlag.XX)) {
      throw new MuninnCommandException("XX and NX options at the same time are not compatible");
    }
    final long ordering =
        flags.stream()
            .filter(flag -> flag == AddFlag.NX || flag == AddFlag.GT || flag == AddFlag.LT)
            .count();
    if (ordering > 1) {
      throw new MuninnCommandException(
          "GT, LT, and/or NX options at the same time are not compatible");
    }
  }

  /** What the command name fixes, and whether options such as REV may override it. */
  private record RangeOptions(boolean reversed, boolean byScore, boolean configurable) {}

  private static SortedSetCommand.Range range(final List<Bytes> args, final RangeOptions defaults) {
    boolean reversed = defaults.reversed;
    boolean byScore = defaults.byScore;
    boolean withScores = false;
    Limit limit = Limit.NONE;
    for (int i = 3; i < args.size(); i++) {
      final String option = Arguments.keyword(args.get(i));
      if (option.equals("WITHSCORES")) {
        withScores = true;
      } else if (option.equals("LIMIT") && i + 2 < args.size()) {
        limit = new Limit(integer(args.get(i + 1)), integer(args.get(i + 2)));
        i += 2;
      } else if (option.equals("REV") && defaults.configurable) {
        reversed = true;
      } else if (option.equals("BYSCORE") && defaults.configurable) {
        byScore = true;
      } else {
        throw Arguments.syntaxError();
      }
    }
    if (byScore) {
      // Reversed score ranges are written from the highest score to the lowest.
      final ScoreRange range =
          reversed ? scoreRange(args.get(2), args.get(1)) : scoreRange(args.get(1), args.get(2));
      return new SortedSetCommand.RangeByScore(args.get(0), range, reversed, withScores, limit);
    }
    if (limit != Limit.NONE) {
      throw new MuninnCommandException(
          "syntax error, LIMIT is only supported in combination with either BYSCORE or BYLEX");
    }
    return new SortedSetCommand.RangeByRank(
        args.get(0), integer(args.get(1)), integer(args.get(2)), reversed, withScores);
  }

  private static ScoreRange scoreRange(final Bytes min, final Bytes max) {
    return new ScoreRange(bound(min), isExclusive(min), bound(max), isExclusive(max));
  }

  private static boolean isExclusive(final Bytes bound) {
    return bound.length() > 0 && bound.byteAt(0) == '(';
  }

  private static double bound(final Bytes bound) {
    return Numbers.parseDouble(isExclusive(bound) ? bound.slice(1, bound.length()) : bound)
        .orElseThrow(() -> new MuninnCommandException("min or max is not a float"));
  }

  private static Command rangeInto(final List<Bytes> args) {
    final List<Bytes> source = args.subList(1, args.size());
    if (source.stream().skip(3).map(Arguments::keyword).anyMatch("WITHSCORES"::equals)) {
      throw Arguments.syntaxError();
    }
    return new SortedSetCommand.RangeInto(
        args.get(0), range(source, new RangeOptions(false, false, true)));
  }

  private static void defineCombinations(final CommandTable table) {
    final Map<String, Operation> operations =
        Map.of(
            "ZUNION", Operation.UNION,
            "ZINTER", Operation.INTERSECTION,
            "ZDIFF", Operation.DIFFERENCE);
    operations.forEach(
        (name, operation) -> {
          table.define(name, 2, UNLIMITED, args -> combine(args, operation, name, true));
          table.define(
              name + "STORE",
              3,
              UNLIMITED,
              args ->
                  new SortedSetCommand.CombineInto(
                      args.getFirst(),
                      combine(args.subList(1, args.size()), operation, name + "STORE", false)));
        });
  }

  private static SortedSetCommand.Combine combine(
      final List<Bytes> args,
      final Operation operation,
      final String command,
      final boolean repliesWithMembers) {
    final List<Bytes> keys =
        Arguments.countedKeys(
            args,
            new MuninnCommandException(
                "at least 1 input key is needed for '"
                    + command.toLowerCase(Locale.ROOT)
                    + "' command"),
            Arguments.syntaxError());
    List<Double> weights = Collections.nCopies(keys.size(), 1.0);
    Aggregate aggregate = Aggregate.SUM;
    boolean withScores = false;
    int next = keys.size() + 1;
    while (next < args.size()) {
      final String option = Arguments.keyword(args.get(next++));
      final int remaining = args.size() - next;
      if (option.equals("WITHSCORES") && repliesWithMembers) {
        withScores = true;
      } else if (option.equals("WEIGHTS")
          && operation != Operation.DIFFERENCE
          && remaining >= keys.size()) {
        weights =
            args.subList(next, next + keys.size()).stream().map(SortedSetSyntax::weight).toList();
        next += keys.size();
      } else if (option.equals("AGGREGATE")
          && operation != Operation.DIFFERENCE
          && remaining >= 1) {
        aggregate = aggregate(args.get(next++));
      } else {
        throw Arguments.syntaxError();
      }
    }
    return new SortedSetCommand.Combine(operation, keys, weights, aggregate, withScores);
  }

  private static double weight(final Bytes argument) {
    return Numbers.parseDouble(argument)
        .orElseThrow(() -> new MuninnCommandException("weight value is not a float"));
  }

  private static Aggregate aggregate(final Bytes argument) {
    return switch (Arguments.keyword(argument)) {
      case "SUM" -> Aggregate.SUM;
      case "MIN" -> Aggregate.MIN;
      case "MAX" -> Aggregate.MAX;
      default -> throw Arguments.syntaxError();
    };
  }
}
