package io.github.ghiloufibg.muninn.store;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.ghiloufibg.muninn.core.Bytes;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;

class RListTest {

  @Test
  void random_operations_match_an_array_list() {
    for (final EncodingLimits limits : Encodings.ALL) {
      final Random random = new Random(11);
      final RList list = new RList(limits);
      final List<Bytes> model = new ArrayList<>();
      for (int step = 0; step < 6_000; step++) {
        applyRandomOperation(random, list, model);
        assertThat(list.size()).isEqualTo(model.size());
        if (step % 50 == 0) {
          assertThat(list.range(0, list.size())).isEqualTo(model);
        }
      }
      assertThat(list.range(0, list.size())).isEqualTo(model);
    }
  }

  private static void applyRandomOperation(
      final Random random, final RList list, final List<Bytes> model) {
    final Bytes value = Bytes.of("v".repeat(random.nextInt(200)) + random.nextInt(5));
    final int operation = model.isEmpty() ? 0 : random.nextInt(9);
    switch (operation) {
      case 0, 1 -> {
        list.addLast(value);
        model.addLast(value);
      }
      case 2 -> {
        list.addFirst(value);
        model.addFirst(value);
      }
      case 3, 4 -> {
        final int index = random.nextInt(model.size() + 1);
        list.insert(index, value);
        model.add(index, value);
      }
      case 5 -> assertThat(list.removeFirst()).isEqualTo(model.removeFirst());
      case 6 -> assertThat(list.removeLast()).isEqualTo(model.removeLast());
      case 7 -> {
        final int index = random.nextInt(model.size());
        list.set(index, value);
        model.set(index, value);
      }
      default -> {
        final int index = random.nextInt(model.size());
        assertThat(list.get(index)).isEqualTo(model.get(index));
        assertThat(list.range(index, model.size())).isEqualTo(model.subList(index, model.size()));
      }
    }
  }

  @Test
  void trim_and_remove_matching_keep_the_right_elements() {
    for (final EncodingLimits limits : Encodings.ALL) {
      final RList list = listOf(limits, "a", "b", "a", "c", "a");
      assertThat(list.removeMatching(Bytes.of("a"), 2, true)).isEqualTo(2);
      assertThat(list.range(0, list.size())).isEqualTo(listOf(limits, "a", "b", "c").range(0, 3));

      list.trim(1, 2);
      assertThat(list.range(0, list.size())).containsExactly(Bytes.of("b"));
      assertThat(list.removeMatching(Bytes.of("missing"), Integer.MAX_VALUE, false)).isZero();
    }
  }

  @Test
  void conversion_happens_exactly_past_each_limit() {
    final EncodingLimits limits = new EncodingLimits(4, 8, 0);
    final RList byCount = listOf(limits, "1", "2", "3");
    assertThat(byCount.encoding()).isEqualTo(Encoding.LISTPACK);
    byCount.addLast(Bytes.of("4"));
    assertThat(byCount.encoding()).isEqualTo(Encoding.LISTPACK);
    byCount.addLast(Bytes.of("5"));
    assertThat(byCount.encoding()).isEqualTo(Encoding.QUICKLIST);

    final RList bySize = listOf(limits, "x".repeat(8));
    assertThat(bySize.encoding()).isEqualTo(Encoding.LISTPACK);
    bySize.set(0, Bytes.of("x".repeat(9)));
    assertThat(bySize.encoding()).isEqualTo(Encoding.QUICKLIST);
    assertThat(bySize.get(0)).isEqualTo(Bytes.of("x".repeat(9)));
  }

  @Test
  void values_beyond_the_node_size_survive_a_quicklist() {
    final Bytes huge = Bytes.of("h".repeat(50_000));
    final RList list = listOf(Encodings.FULL_ONLY, "a", "b");
    list.insert(1, huge);

    assertThat(list.range(0, 3)).containsExactly(Bytes.of("a"), huge, Bytes.of("b"));
    assertThat(list.sizeInBytes()).isGreaterThan(50_000);
  }

  private static RList listOf(final EncodingLimits limits, final String... values) {
    final RList list = new RList(limits);
    for (final String value : values) {
      list.addLast(Bytes.of(value));
    }
    return list;
  }
}
