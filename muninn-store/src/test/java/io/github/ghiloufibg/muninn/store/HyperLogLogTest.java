package io.github.ghiloufibg.muninn.store;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.ghiloufibg.muninn.core.Bytes;
import java.util.Arrays;
import org.assertj.core.data.Percentage;
import org.junit.jupiter.api.Test;

class HyperLogLogTest {

  private static final int DENSE_BYTES = 12_304;

  private static HyperLogLog containing(final int from, final int to) {
    final HyperLogLog log = HyperLogLog.empty();
    for (int i = from; i < to; i++) {
      log.add(Bytes.of("element:" + i));
    }
    return log;
  }

  private static HyperLogLog copy(final HyperLogLog log) {
    return HyperLogLog.decode(log.encode()).orElseThrow();
  }

  @Test
  void counts_are_close_at_every_size() {
    for (final int size : new int[] {1, 10, 100, 1_000, 10_000, 200_000}) {
      final HyperLogLog log = containing(0, size);
      assertThat(log.count()).isCloseTo(size, Percentage.withPercentage(2));
      assertThat(copy(log).count()).isEqualTo(log.count());
      assertThat(copy(log).encode()).isEqualTo(log.encode());
    }
    assertThat(HyperLogLog.empty().count()).isZero();
  }

  @Test
  void whether_an_element_changes_anything_can_be_told_without_decoding() {
    for (final int size : new int[] {0, 100, 20_000}) {
      final Bytes text = containing(0, size).encode();
      for (int i = size; i < size + 2_000; i++) {
        final Bytes element = Bytes.of("element:" + i);
        final boolean changes = HyperLogLog.decode(text).orElseThrow().add(element);
        assertThat(HyperLogLog.covers(text, element)).isEqualTo(!changes);
      }
    }
    assertThat(HyperLogLog.covers(Bytes.of("something else"), Bytes.of("a"))).isFalse();
  }

  @Test
  void small_ones_take_little_space_and_large_ones_have_a_fixed_size() {
    assertThat(containing(0, 100).encode().length()).isLessThan(500);
    assertThat(containing(0, 100_000).encode().length()).isEqualTo(DENSE_BYTES);
  }

  @Test
  void merging_counts_common_elements_once() {
    final HyperLogLog merged = containing(0, 20_000);
    merged.merge(containing(10_000, 30_000));
    assertThat(merged.count()).isEqualTo(containing(0, 30_000).count());
    assertThat(merged.add(Bytes.of("element:5"))).isFalse();
  }

  @Test
  void other_strings_and_damaged_ones_are_refused() {
    final byte[] sparse = containing(0, 100).encode().array();
    final byte[] unknownEncoding = sparse.clone();
    unknownEncoding[4] = 2;
    final byte[] tooManyRegisters = Arrays.copyOf(sparse, sparse.length + 1);
    final byte[] truncated = Arrays.copyOf(sparse, sparse.length - 1);
    final byte[] shortDense = Arrays.copyOf(containing(0, 100_000).encode().array(), 500);

    assertThat(HyperLogLog.isMarked(Bytes.of("HYLL"))).isFalse();
    assertThat(HyperLogLog.isMarked(Bytes.of("a string that is long enough"))).isFalse();
    assertThat(HyperLogLog.isMarked(Bytes.wrap(unknownEncoding))).isFalse();
    assertThat(HyperLogLog.isMarked(Bytes.wrap(shortDense))).isFalse();
    assertThat(HyperLogLog.decode(Bytes.wrap(shortDense))).isEmpty();
    assertThat(HyperLogLog.isMarked(Bytes.wrap(truncated))).isTrue();
    assertThat(HyperLogLog.decode(Bytes.wrap(truncated))).isEmpty();
    assertThat(HyperLogLog.decode(Bytes.wrap(tooManyRegisters))).isEmpty();
  }
}
