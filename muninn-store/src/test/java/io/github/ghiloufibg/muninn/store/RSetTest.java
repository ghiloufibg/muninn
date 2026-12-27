package io.github.ghiloufibg.muninn.store;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.ghiloufibg.muninn.core.Bytes;
import java.util.HashSet;
import java.util.Random;
import java.util.Set;
import org.junit.jupiter.api.Test;

class RSetTest {

  @Test
  void random_operations_match_a_hash_set() {
    for (final EncodingLimits limits : Encodings.ALL) {
      for (final String prefix : new String[] {"", "m"}) {
        final Random random = new Random(5);
        final RSet set = new RSet(limits);
        final Set<Bytes> model = new HashSet<>();
        for (int step = 0; step < 5_000; step++) {
          final Bytes member = Bytes.of(prefix + (random.nextInt(60) - 30));
          if (random.nextInt(3) > 0) {
            assertThat(set.add(member)).isEqualTo(model.add(member));
          } else {
            assertThat(set.remove(member)).isEqualTo(model.remove(member));
          }
          assertThat(set.contains(member)).isEqualTo(model.contains(member));
        }
        assertThat(set.members()).containsExactlyInAnyOrderElementsOf(model);
      }
    }
  }

  @Test
  void integers_stay_in_an_intset_until_its_limit() {
    final RSet set = new RSet(new EncodingLimits(2, 64, 3));
    add(set, "3", "1", "2");
    assertThat(set.encoding()).isEqualTo(Encoding.INTSET);
    assertThat(set.members()).containsExactly(Bytes.of("1"), Bytes.of("2"), Bytes.of("3"));
    add(set, "4");
    assertThat(set.encoding()).isEqualTo(Encoding.HASHTABLE);
    assertThat(set.size()).isEqualTo(4);
  }

  @Test
  void a_non_integer_moves_an_intset_to_the_right_encoding() {
    final RSet small = new RSet(new EncodingLimits(3, 64, 10));
    add(small, "1", "2", "x");
    assertThat(small.encoding()).isEqualTo(Encoding.LISTPACK);
    add(small, "y");
    assertThat(small.encoding()).isEqualTo(Encoding.HASHTABLE);

    final RSet large = new RSet(new EncodingLimits(3, 64, 10));
    add(large, "1", "2", "3", "x");
    assertThat(large.encoding()).isEqualTo(Encoding.HASHTABLE);
    assertThat(large.contains(Bytes.of("2"))).isTrue();
  }

  @Test
  void random_members_come_from_the_set_in_every_encoding() {
    for (final EncodingLimits limits : Encodings.ALL) {
      final RSet set = new RSet(limits);
      add(set, "1", "2", "3");
      final Set<Bytes> seen = new HashSet<>();
      final Random random = new Random(1);
      for (int i = 0; i < 200; i++) {
        seen.add(set.random(random));
      }
      assertThat(seen).containsExactlyInAnyOrder(Bytes.of("1"), Bytes.of("2"), Bytes.of("3"));
    }
  }

  private static void add(final RSet set, final String... members) {
    for (final String member : members) {
      set.add(Bytes.of(member));
    }
  }
}
