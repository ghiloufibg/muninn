package io.github.ghiloufibg.muninn.core;

/** An interval of sorted set scores whose bounds can each be exclusive. */
public record ScoreRange(double min, boolean minExclusive, double max, boolean maxExclusive) {

  public boolean contains(final double score) {
    return !isBefore(score) && !isAfter(score);
  }

  /** True if the score lies below the range. */
  public boolean isBefore(final double score) {
    return minExclusive ? score <= min : score < min;
  }

  /** True if the score lies above the range. */
  public boolean isAfter(final double score) {
    return maxExclusive ? score >= max : score > max;
  }
}
