package io.github.ghiloufibg.muninn.store;

import io.github.ghiloufibg.muninn.core.Bytes;

/** Ordered by score, then by member bytes, which is the order of every sorted set. */
public record ScoredMember(Bytes member, double score) implements Comparable<ScoredMember> {

  @Override
  public int compareTo(final ScoredMember other) {
    return compare(score, member, other.score, other.member);
  }

  static int compare(
      final double leftScore,
      final Bytes leftMember,
      final double rightScore,
      final Bytes rightMember) {
    final int byScore = Double.compare(leftScore, rightScore);
    return byScore != 0 ? byScore : leftMember.compareTo(rightMember);
  }
}
