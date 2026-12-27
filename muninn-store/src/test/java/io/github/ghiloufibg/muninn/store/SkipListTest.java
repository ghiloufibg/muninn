package io.github.ghiloufibg.muninn.store;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.ghiloufibg.muninn.core.Bytes;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;

class SkipListTest {

  private final SkipList list = new SkipList(new Random(3));
  private final TreeSet<ScoredMember> model = new TreeSet<>();

  @Test
  void random_changes_match_a_reference_while_growing_and_shrinking() {
    final Random random = new Random(7);
    // Alternating between mostly inserts and mostly removals forces splits, merges and unlinking.
    for (int phase = 0; phase < 6; phase++) {
      final int insertPercent = phase % 2 == 0 ? 85 : 10;
      for (int i = 0; i < 4_000; i++) {
        final ScoredMember entry = entry(random.nextInt(500), random.nextInt(20));
        if (random.nextInt(100) < insertPercent) {
          insert(entry);
        } else if (!model.isEmpty()) {
          final ScoredMember candidate = model.ceiling(entry);
          remove(candidate == null ? model.first() : candidate);
        }
        if (i % 200 == 0) {
          assertMatchesModel();
        }
      }
      assertMatchesModel();
    }
  }

  @Test
  void draining_from_either_end_leaves_a_usable_list() {
    for (final boolean fromStart : List.of(true, false)) {
      for (int i = 0; i < 1_000; i++) {
        insert(entry(i, i));
      }
      while (!model.isEmpty()) {
        remove(fromStart ? model.first() : model.last());
        if (model.size() % 50 == 0) {
          assertMatchesModel();
        }
      }
    }
    insert(entry(1, 1));
    assertMatchesModel();
  }

  @Test
  void descending_and_ascending_inserts_stay_ordered() {
    for (int i = 0; i < 1_000; i++) {
      insert(entry(i, 0));
      insert(entry(-i, 1));
    }
    assertMatchesModel();
  }

  private void insert(final ScoredMember entry) {
    if (model.add(entry)) {
      list.insert(entry);
    }
  }

  private void remove(final ScoredMember entry) {
    model.remove(entry);
    list.remove(entry);
  }

  private void assertMatchesModel() {
    final List<ScoredMember> expected = List.copyOf(model);
    assertThat(list.size()).isEqualTo(expected.size());
    assertThat(range(0, expected.size())).isEqualTo(expected);
    for (int rank = 0; rank < expected.size(); rank += 7) {
      final ScoredMember entry = expected.get(rank);
      assertThat(list.countLeading(other -> other.compareTo(entry) < 0)).isEqualTo(rank);
      final int end = Math.min(expected.size(), rank + 3);
      assertThat(range(rank, end)).isEqualTo(expected.subList(rank, end));
    }
  }

  private List<ScoredMember> range(final int from, final int to) {
    final List<ScoredMember> entries = new ArrayList<>();
    list.forEach(from, to, entries::add);
    return entries;
  }

  private static ScoredMember entry(final int score, final int member) {
    return new ScoredMember(Bytes.of("m" + member), score);
  }
}
