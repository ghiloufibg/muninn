package io.github.ghiloufibg.muninn.store;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.ghiloufibg.muninn.core.Bytes;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class OffHeapMemoryTest {

  private static final Bytes KEY = Bytes.of("k");

  private record Stored(OffHeapMemory.Block block, Bytes expected) {}

  private final OffHeapMemory memory = new OffHeapMemory();
  private long now = 1_000;
  private final Keyspace keyspace =
      new Keyspace(2, EncodingLimits.DEFAULT, () -> Instant.ofEpochMilli(now), new Random(1));
  private final Db db = keyspace.db(0);

  @AfterEach
  void release() {
    memory.close();
    keyspace.close();
  }

  @Test
  void strings_of_every_size_survive_random_storing_and_freeing() {
    final Random random = new Random(7);
    final List<Stored> stored = new ArrayList<>();
    for (int step = 0; step < 20_000; step++) {
      // Alternating between growing and shrinking empties regions and reuses them for other sizes.
      final boolean growing = step / 2_000 % 2 == 0;
      if (stored.isEmpty() || random.nextInt(10) < (growing ? 7 : 3)) {
        final byte[] data = new byte[(int) Math.pow(2, random.nextDouble(18))];
        random.nextBytes(data);
        stored.add(new Stored(memory.store(data, data.length), Bytes.wrap(data)));
      } else {
        final Stored chosen = stored.remove(random.nextInt(stored.size()));
        assertThat(readAll(chosen.block())).isEqualTo(chosen.expected());
        chosen.block().free();
      }
      assertThat(memory.usedBytes()).isLessThanOrEqualTo(memory.reservedBytes());
    }
    stored.forEach(each -> assertThat(readAll(each.block())).isEqualTo(each.expected()));
    stored.forEach(each -> each.block().free());
    assertThat(memory.usedBytes()).isZero();
    assertThat(memory.reservedBytes()).isLessThanOrEqualTo(8L * OffHeapMemory.REGION_BYTES);
  }

  @Test
  void strings_at_the_edges_of_slot_sizes_fit() {
    for (final int length :
        List.of(0, 1, 63, 64, 65, OffHeapMemory.LARGEST_SLOT, OffHeapMemory.LARGEST_SLOT + 1)) {
      final Bytes value = Bytes.wrap(new byte[length]);
      final OffHeapMemory.Block block = memory.store(value.array(), value.length());
      assertThat(readAll(block)).isEqualTo(value);
      assertThat(block.reservedBytes()).isGreaterThanOrEqualTo(length);
      block.free();
    }
  }

  @Test
  void nothing_beyond_a_string_can_be_reached() {
    final OffHeapMemory.Block block = memory.store(new byte[10], 10);
    memory.store(new byte[10], 10);
    final Bytes two = Bytes.of("ab");
    assertThatThrownBy(() -> block.byteAt(10)).isInstanceOf(IndexOutOfBoundsException.class);
    assertThatThrownBy(() -> block.longAt(3)).isInstanceOf(IndexOutOfBoundsException.class);
    assertThatThrownBy(() -> block.write(9, two)).isInstanceOf(IndexOutOfBoundsException.class);
    assertThatThrownBy(() -> block.setByte(-1, (byte) 1))
        .isInstanceOf(IndexOutOfBoundsException.class);
  }

  @Test
  void a_freed_string_can_be_neither_read_nor_freed_again() {
    final OffHeapMemory.Block block = memory.store(new byte[5], 5);
    block.free();
    assertThatThrownBy(() -> readAll(block)).isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(block::free).isInstanceOf(IllegalStateException.class);
  }

  @Test
  void every_way_of_losing_a_value_frees_it() {
    keyspace.storeOffHeap(10);
    db.put(KEY, large('a'));
    assertThat(keyspace.offHeapUsedBytes()).isPositive();
    db.put(KEY, large('b'));
    db.rename(KEY, Bytes.of("moved"));
    db.put(Bytes.of("target"), large('c'));
    db.rename(Bytes.of("moved"), Bytes.of("target"));
    assertThat(db.find(Bytes.of("target"), RString.class).orElseThrow().bytes())
        .isEqualTo(large('b').bytes());
    db.remove(Bytes.of("target"));
    assertThat(keyspace.offHeapUsedBytes()).isZero();

    db.put(KEY, large('a'));
    db.expireAt(KEY, now + 10);
    now += 10;
    assertThat(db.contains(KEY)).isFalse();
    assertThat(keyspace.offHeapUsedBytes()).isZero();

    db.put(KEY, large('a'));
    db.evict(KEY);
    db.put(KEY, large('a'));
    db.put(KEY, RString.of(1));
    db.put(KEY, large('a'));
    db.clear();
    assertThat(keyspace.offHeapUsedBytes()).isZero();
    assertThat(keyspace.usedBytes()).isZero();
  }

  @Test
  void short_strings_and_numbers_stay_on_the_heap() {
    keyspace.storeOffHeap(10);
    db.put(KEY, RString.of(Bytes.of("short")));
    db.put(Bytes.of("number"), RString.of(Long.MAX_VALUE));
    assertThat(keyspace.offHeapUsedBytes()).isZero();
  }

  @Test
  void parts_can_be_read_without_the_rest() {
    keyspace.storeOffHeap(1);
    db.put(KEY, RString.of(Bytes.of("hello world")));
    final RString value = db.find(KEY, RString.class).orElseThrow();
    assertThat(value.length()).isEqualTo(11);
    assertThat(value.slice(6, 11)).isEqualTo(Bytes.of("world"));
    assertThat(value.encoding()).isEqualTo(Encoding.RAW);
    assertThat(value.asLong()).isEmpty();
  }

  private static RString large(final char filler) {
    return RString.of(Bytes.of(Character.toString(filler).repeat(1_000)));
  }

  private static Bytes readAll(final OffHeapMemory.Block block) {
    return block.read(0, block.length());
  }
}
