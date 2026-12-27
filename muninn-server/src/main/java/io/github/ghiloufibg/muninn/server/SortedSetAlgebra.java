package io.github.ghiloufibg.muninn.server;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.core.exception.MuninnTypeException;
import io.github.ghiloufibg.muninn.protocol.command.SortedSetCommand;
import io.github.ghiloufibg.muninn.protocol.command.SortedSetCommand.Aggregate;
import io.github.ghiloufibg.muninn.store.Db;
import io.github.ghiloufibg.muninn.store.RSet;
import io.github.ghiloufibg.muninn.store.RSortedSet;
import io.github.ghiloufibg.muninn.store.RedisValue;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

/** Combines sorted sets into one. Plain sets take part too, with a score of one per member. */
final class SortedSetAlgebra {

  private static final double PLAIN_MEMBER_SCORE = 1;

  private SortedSetAlgebra() {}

  static Map<Bytes, Double> combine(final Db db, final SortedSetCommand.Combine command) {
    // Every key is read first so that a wrong type fails whatever the other sets hold.
    final List<Map<Bytes, Double>> inputs =
        IntStream.range(0, command.keys().size())
            .mapToObj(i -> read(db, command.keys().get(i), command.weights().get(i)))
            .toList();
    final Map<Bytes, Double> result = inputs.getFirst();
    for (final Map<Bytes, Double> other : inputs.subList(1, inputs.size())) {
      switch (command.operation()) {
        case UNION ->
            other.forEach(
                (member, score) ->
                    result.merge(member, score, (a, b) -> aggregate(command.aggregate(), a, b)));
        case INTERSECTION -> {
          result.keySet().retainAll(other.keySet());
          result.replaceAll(
              (member, score) -> aggregate(command.aggregate(), score, other.get(member)));
        }
        case DIFFERENCE -> result.keySet().removeAll(other.keySet());
      }
    }
    return result;
  }

  private static Map<Bytes, Double> read(final Db db, final Bytes key, final double weight) {
    final Map<Bytes, Double> scores = new LinkedHashMap<>();
    final RedisValue value = db.find(key).orElse(null);
    switch (value) {
      case null -> {
        // A missing key counts as an empty set.
      }
      case RSet set ->
          set.forEach(member -> scores.put(member, numberOrZero(weight * PLAIN_MEMBER_SCORE)));
      case RSortedSet set ->
          set.range(0, set.size())
              .forEach(entry -> scores.put(entry.member(), numberOrZero(weight * entry.score())));
      default -> throw new MuninnTypeException();
    }
    return scores;
  }

  private static double aggregate(
      final Aggregate aggregate, final double left, final double right) {
    return switch (aggregate) {
      case SUM -> numberOrZero(left + right);
      case MIN -> Math.min(left, right);
      case MAX -> Math.max(left, right);
    };
  }

  // Infinities can cancel out, and Redis counts the result as zero.
  private static double numberOrZero(final double score) {
    return Double.isNaN(score) ? 0 : score;
  }
}
