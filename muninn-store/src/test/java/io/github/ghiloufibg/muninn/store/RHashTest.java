package io.github.ghiloufibg.muninn.store;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.ghiloufibg.muninn.core.Bytes;
import java.util.HashMap;
import java.util.Map;
import java.util.Random;
import org.junit.jupiter.api.Test;

class RHashTest {

  @Test
  void random_operations_match_a_hash_map() {
    for (final EncodingLimits limits : Encodings.ALL) {
      final Random random = new Random(3);
      final RHash hash = new RHash(limits);
      final Map<Bytes, Bytes> model = new HashMap<>();
      for (int step = 0; step < 10_000; step++) {
        final Bytes field = Bytes.of("f" + random.nextInt(60));
        if (random.nextInt(3) > 0) {
          final Bytes value = Bytes.of("v".repeat(random.nextInt(20)));
          assertThat(hash.put(field, value)).isEqualTo(model.put(field, value) == null);
        } else {
          assertThat(hash.remove(field)).isEqualTo(model.remove(field) != null);
        }
        assertThat(hash.get(field)).isEqualTo(model.get(field));
        assertThat(hash.size()).isEqualTo(model.size());
      }
      assertThat(contents(hash)).isEqualTo(model);
    }
  }

  @Test
  void a_value_equal_to_a_field_name_is_not_mistaken_for_it() {
    final RHash hash = new RHash(Encodings.COMPACT_ONLY);
    hash.put(Bytes.of("a"), Bytes.of("b"));

    assertThat(hash.contains(Bytes.of("b"))).isFalse();
  }

  @Test
  void conversion_happens_exactly_past_each_limit() {
    final RHash byCount = new RHash(new EncodingLimits(2, 8, 0));
    byCount.put(Bytes.of("1"), Bytes.of("a"));
    byCount.put(Bytes.of("2"), Bytes.of("b"));
    byCount.put(Bytes.of("2"), Bytes.of("c"));
    assertThat(byCount.encoding()).isEqualTo(Encoding.LISTPACK);
    byCount.put(Bytes.of("3"), Bytes.of("d"));
    assertThat(byCount.encoding()).isEqualTo(Encoding.HASHTABLE);
    assertThat(byCount.get(Bytes.of("2"))).isEqualTo(Bytes.of("c"));

    final RHash bySize = new RHash(new EncodingLimits(2, 8, 0));
    bySize.put(Bytes.of("f"), Bytes.of("x".repeat(8)));
    assertThat(bySize.encoding()).isEqualTo(Encoding.LISTPACK);
    bySize.put(Bytes.of("f"), Bytes.of("x".repeat(9)));
    assertThat(bySize.encoding()).isEqualTo(Encoding.HASHTABLE);
  }

  @Test
  void size_estimate_returns_to_its_start_after_removals() {
    final RHash hash = new RHash(Encodings.FULL_ONLY);
    hash.put(Bytes.of("keep"), Bytes.of("x"));
    final long before = hash.sizeInBytes();
    hash.put(Bytes.of("temp"), Bytes.of("yy"));
    hash.put(Bytes.of("temp"), Bytes.of("yyyy"));
    hash.remove(Bytes.of("temp"));

    assertThat(hash.sizeInBytes()).isEqualTo(before);
  }

  private static Map<Bytes, Bytes> contents(final RHash hash) {
    final Map<Bytes, Bytes> contents = new HashMap<>();
    hash.forEach(contents::put);
    return contents;
  }
}
