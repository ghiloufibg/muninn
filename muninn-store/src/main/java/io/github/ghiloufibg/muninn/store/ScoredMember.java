package io.github.ghiloufibg.muninn.store;

import io.github.ghiloufibg.muninn.core.Bytes;
import java.util.Comparator;

/** Ordered by score, then by member bytes, which is the order of every sorted set. */
public record ScoredMember(Bytes member, double score) implements Comparable<ScoredMember> {

  private static final Comparator<ScoredMember> ORDER =
      Comparator.comparingDouble(ScoredMember::score).thenComparing(ScoredMember::member);

  @Override
  public int compareTo(final ScoredMember other) {
    return ORDER.compare(this, other);
  }
}
