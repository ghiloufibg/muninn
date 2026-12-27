package io.github.ghiloufibg.muninn.store;

public record ScoreRange(double min, boolean minExclusive, double max, boolean maxExclusive) {

  boolean startsAtOrBefore(final double score) {
    return minExclusive ? score > min : score >= min;
  }

  boolean endsAtOrAfter(final double score) {
    return maxExclusive ? score < max : score <= max;
  }

  public boolean contains(final double score) {
    return startsAtOrBefore(score) && endsAtOrAfter(score);
  }
}
