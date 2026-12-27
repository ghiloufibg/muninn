package io.github.ghiloufibg.muninn.store;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.core.ScoreRange;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.junit.jupiter.api.Test;

class RSortedSetTest {

  @Test
  void random_operations_match_a_sorted_model() {
    for (final EncodingLimits limits : Encodings.ALL) {
      final Random random = new Random(9);
      final RSortedSet set = new RSortedSet(limits, random);
      final Map<Bytes, Double> model = new HashMap<>();
      for (int step = 0; step < 8_000; step++) {
        final Bytes member = Bytes.of("m" + random.nextInt(300));
        if (random.nextInt(4) > 0) {
          // Few distinct scores, so that ties broken by member are common.
          final double score = random.nextInt(20) - 10;
          assertThat(set.put(member, score)).isEqualTo(model.put(member, score) == null);
        } else {
          assertThat(set.remove(member)).isEqualTo(model.remove(member) != null);
        }
        if (step % 40 == 0) {
          assertMatches(set, model, random);
        }
      }
    }
  }

  private static void assertMatches(
      final RSortedSet set, final Map<Bytes, Double> model, final Random random) {
    final List<ScoredMember> expected = new ArrayList<>();
    model.forEach((member, score) -> expected.add(new ScoredMember(member, score)));
    expected.sort(null);

    assertThat(set.size()).isEqualTo(expected.size());
    assertThat(set.range(0, set.size())).isEqualTo(expected);
    if (expected.isEmpty()) {
      return;
    }
    final int rank = random.nextInt(expected.size());
    assertThat(set.rank(expected.get(rank).member())).hasValue(rank);
    assertThat(set.score(expected.get(rank).member())).hasValue(expected.get(rank).score());
    assertThat(set.range(rank, set.size())).isEqualTo(expected.subList(rank, expected.size()));

    final ScoreRange range =
        new ScoreRange(
            random.nextInt(10) - 10,
            random.nextBoolean(),
            random.nextInt(10),
            random.nextBoolean());
    assertThat(set.range(set.rangeStart(range), set.rangeEnd(range)))
        .isEqualTo(expected.stream().filter(entry -> range.contains(entry.score())).toList());
  }

  @Test
  void absent_members_have_no_score_or_rank() {
    for (final EncodingLimits limits : Encodings.ALL) {
      final RSortedSet set = new RSortedSet(limits, new Random());
      set.put(Bytes.of("a"), 1);

      assertThat(set.score(Bytes.of("b"))).isEmpty();
      assertThat(set.rank(Bytes.of("b"))).isEmpty();
      assertThat(set.remove(Bytes.of("b"))).isFalse();
    }
  }

  @Test
  void negative_zero_ties_with_zero() {
    for (final EncodingLimits limits : Encodings.ALL) {
      final RSortedSet set = new RSortedSet(limits, new Random());
      set.put(Bytes.of("b"), -0.0);
      set.put(Bytes.of("a"), 0.0);

      assertThat(set.range(0, 2))
          .extracting(ScoredMember::member)
          .containsExactly(Bytes.of("a"), Bytes.of("b"));
    }
  }

  @Test
  void conversion_happens_exactly_past_each_limit() {
    final RSortedSet byCount = new RSortedSet(new EncodingLimits(2, 4, 0), new Random());
    byCount.put(Bytes.of("a"), 2);
    byCount.put(Bytes.of("b"), 1);
    assertThat(byCount.encoding()).isEqualTo(Encoding.LISTPACK);
    byCount.put(Bytes.of("c"), 0);
    assertThat(byCount.encoding()).isEqualTo(Encoding.SKIPLIST);
    assertThat(byCount.range(0, 3)).extracting(ScoredMember::score).containsExactly(0.0, 1.0, 2.0);

    final RSortedSet bySize = new RSortedSet(new EncodingLimits(2, 4, 0), new Random());
    bySize.put(Bytes.of("four"), 1);
    assertThat(bySize.encoding()).isEqualTo(Encoding.LISTPACK);
    bySize.put(Bytes.of("fives"), 1);
    assertThat(bySize.encoding()).isEqualTo(Encoding.SKIPLIST);
  }
}
