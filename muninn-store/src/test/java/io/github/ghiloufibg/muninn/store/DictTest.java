package io.github.ghiloufibg.muninn.store;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.ghiloufibg.muninn.core.Bytes;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class DictTest {

  private final Dict<Integer> dict = new Dict<>();

  @Test
  void a_scan_finds_every_lasting_entry_while_the_table_grows_and_shrinks() {
    for (final boolean growing : List.of(true, false)) {
      final Dict<Integer> dict = new Dict<>();
      final int lasting = 500;
      final int passing = 20_000;
      for (int i = 0; i < lasting; i++) {
        dict.put(Bytes.of("lasting" + i), i);
      }
      for (int i = 0; !growing && i < passing; i++) {
        dict.put(Bytes.of("passing" + i), i);
      }
      final int capacityBefore = dict.capacity();
      final Set<Integer> seen = new HashSet<>();
      int next = 0;
      long cursor = 0;
      do {
        cursor =
            dict.scan(
                cursor,
                5,
                (key, value) -> {
                  if (key.toString().startsWith("lasting")) {
                    seen.add(value);
                  }
                });
        for (int i = 0; i < 100 && next < passing; i++, next++) {
          if (growing) {
            dict.put(Bytes.of("passing" + next), next);
          } else {
            dict.remove(Bytes.of("passing" + next));
          }
        }
      } while (cursor != 0);

      assertThat(seen).hasSize(lasting);
      assertThat(dict.capacity()).isNotEqualTo(capacityBefore);
    }
  }

  @Test
  void a_scan_of_a_stable_table_visits_each_entry_once() {
    final Dict<Integer> dict = new Dict<>();
    for (int i = 0; i < 1_000; i++) {
      dict.put(Bytes.of("key" + i), i);
    }
    while (dict.isRehashing()) {
      dict.get(Bytes.of("key0"));
    }
    final List<Integer> visited = new ArrayList<>();
    long cursor = 0;
    do {
      cursor = dict.scan(cursor, 10, (key, value) -> visited.add(value));
    } while (cursor != 0);

    assertThat(visited).hasSize(1_000).doesNotHaveDuplicates();
  }

  @Test
  void random_operations_match_a_hash_map() {
    final Random random = new Random(42);
    final Map<Bytes, Integer> model = new HashMap<>();
    int checksWhileRehashing = 0;

    for (int step = 0; step < 200_000; step++) {
      // Alternating growth and shrink phases drives the table through both resize directions.
      final boolean growing = step / 20_000 % 2 == 0;
      final Bytes key = Bytes.of(random.nextInt(10_000));
      if (random.nextInt(10) < (growing ? 8 : 2)) {
        assertThat(dict.put(key, step)).isEqualTo(model.put(key, step));
      } else {
        assertThat(dict.remove(key)).isEqualTo(model.remove(key));
      }
      final Bytes probe = Bytes.of(random.nextInt(10_000));
      checksWhileRehashing += dict.isRehashing() ? 1 : 0;
      assertThat(dict.get(probe)).isEqualTo(model.get(probe));
      assertThat(dict.size()).isEqualTo(model.size());
    }

    assertThat(checksWhileRehashing).isPositive();
    assertThat(contents()).isEqualTo(model);
  }

  @Test
  void iteration_mid_rehash_visits_every_key_once() {
    int next = 0;
    while (!dict.isRehashing() || dict.size() < 1_000) {
      dict.put(Bytes.of(next), next);
      next++;
    }

    final int[] visits = new int[next];
    dict.forEach((key, value) -> visits[value]++);

    assertThat(dict.isRehashing()).isTrue();
    assertThat(visits).containsOnly(1);
  }

  @Test
  void table_shrinks_after_mass_removal() {
    for (int i = 0; i < 100_000; i++) {
      dict.put(Bytes.of(i), i);
    }
    final int peak = dict.capacity();
    for (int i = 0; i < 99_990; i++) {
      dict.remove(Bytes.of(i));
    }

    assertThat(dict.capacity()).isLessThan(peak / 100);
    assertThat(dict.get(Bytes.of(99_995))).isEqualTo(99_995);
  }

  @Test
  void sampling_is_roughly_uniform() {
    final int keys = 1_000;
    final int expectedHits = 200;
    for (int i = 0; i < keys; i++) {
      dict.put(Bytes.of(i), i);
    }
    final int[] hits = new int[keys];
    final Random random = new Random(7);
    for (int i = 0; i < keys * expectedHits; i++) {
      hits[dict.randomEntry(random).value()]++;
    }

    // Chain length skews the odds by a small factor, but no key may be starved or dominate.
    assertThat(IntStream.of(hits).boxed())
        .allSatisfy(count -> assertThat(count).isBetween(expectedHits / 10, expectedHits * 4));
  }

  @Test
  void empty_table_has_no_random_entry() {
    assertThat(dict.randomEntry(new Random())).isNull();
    dict.put(Bytes.of("a"), 1);
    dict.clear();
    assertThat(dict.randomEntry(new Random())).isNull();
  }

  private Map<Bytes, Integer> contents() {
    final Map<Bytes, Integer> contents = new HashMap<>();
    dict.forEach(contents::put);
    return contents;
  }
}
