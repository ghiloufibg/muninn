package io.github.ghiloufibg.muninn.store;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.core.StreamId;
import java.util.ArrayList;
import java.util.List;
import java.util.OptionalLong;
import java.util.Random;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

class RStreamTest {

  @Test
  void random_operations_match_a_sorted_map() {
    final Random random = new Random(5);
    final RStream stream = new RStream();
    final TreeMap<StreamId, List<Bytes>> model = new TreeMap<>();
    StreamId last = new StreamId(1, 0);
    for (int step = 0; step < 20_000; step++) {
      final StreamId any = new StreamId(random.nextLong(last.millis() + 2), random.nextLong(4));
      switch (random.nextInt(12)) {
        case 0 -> assertThat(stream.remove(any)).isEqualTo(model.remove(any) != null);
        case 1 -> {
          if (random.nextInt(20) == 0) {
            final int size = random.nextInt(400);
            stream.trimToSize(size, false, 0);
            while (model.size() > size) {
              model.pollFirstEntry();
            }
          }
        }
        case 2 -> {
          if (random.nextInt(20) == 0) {
            stream.trimBefore(any, false, 0);
            model.headMap(any).clear();
          }
        }
        case 3 -> {
          final boolean reversed = random.nextBoolean();
          final StreamId to = new StreamId(any.millis() + random.nextLong(300), 3);
          final List<StreamId> expected =
              new ArrayList<>(model.subMap(any, true, to, true).keySet());
          assertThat(stream.range(any, to, 150, reversed))
              .extracting(StreamEntry::id)
              .isEqualTo((reversed ? expected.reversed() : expected).stream().limit(150).toList());
        }
        default -> {
          last =
              random.nextBoolean()
                  ? last.next().orElseThrow()
                  : new StreamId(last.millis() + 1 + random.nextLong(3), random.nextLong(3));
          final List<Bytes> fields = new ArrayList<>();
          for (int i = random.nextInt(1, 4); i > 0; i--) {
            fields.add(Bytes.of("f" + i));
            fields.add(Bytes.of("v".repeat(random.nextInt(100))));
          }
          stream.append(last, fields);
          model.put(last, fields);
        }
      }
      assertThat(stream.size()).isEqualTo(model.size());
    }
    assertThat(stream.range(StreamId.MIN, StreamId.MAX, Long.MAX_VALUE, false))
        .isEqualTo(
            model.entrySet().stream()
                .map(entry -> new StreamEntry(entry.getKey(), entry.getValue()))
                .toList());
    final RStream.Lookup lookup = stream.lookup();
    for (long millis = 0; millis <= last.millis(); millis++) {
      final StreamId id = new StreamId(millis, 1);
      assertThat(lookup.find(id).map(StreamEntry::fields).orElse(null)).isEqualTo(model.get(id));
    }
    assertThat(stream.first().orElseThrow().id()).isEqualTo(model.firstKey());
    assertThat(stream.last().orElseThrow().id()).isEqualTo(model.lastKey());
  }

  @Test
  void ids_are_unsigned_and_must_increase() {
    final RStream stream = new RStream();
    final StreamId large = new StreamId(-5, -5);
    stream.append(new StreamId(Long.MAX_VALUE, 1), List.of(Bytes.of("a"), Bytes.of("b")));
    stream.append(large, List.of(Bytes.of("c"), Bytes.of("d")));
    assertThat(stream.lookup().find(large)).isPresent();
    assertThat(large).hasToString("18446744073709551611-18446744073709551611");
    assertThat(StreamId.parse(large.toString(), 0)).hasValue(large);
    assertThatThrownBy(() -> stream.append(large, List.of()))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(StreamId.MAX.next()).isEmpty();
    assertThat(StreamId.MIN.previous()).isEmpty();
    assertThat(new StreamId(1, -1).next()).hasValue(new StreamId(2, 0));
    assertThat(new StreamId(2, 0).previous()).hasValue(new StreamId(1, -1));
  }

  @Test
  void approximate_trimming_never_takes_a_block_apart_or_exceeds_its_limit() {
    final RStream stream = filled(1_000);
    assertThat(stream.trimToSize(950, true, 0)).isZero();
    assertThat(stream.trimToSize(850, true, 0)).isEqualTo(100);
    assertThat(stream.trimToSize(0, true, 250)).isEqualTo(200);
    assertThat(stream.size()).isEqualTo(700);
  }

  @Test
  void memory_is_returned_once_everything_is_gone() {
    final long empty = new RStream().sizeInBytes();
    final RStream stream = filled(1_000);
    assertThat(stream.sizeInBytes()).isGreaterThan(empty + 10_000);
    final StreamGroup group = new StreamGroup(StreamId.MIN, OptionalLong.empty());
    stream.addGroup(Bytes.of("g"), group);
    final long withGroup = stream.sizeInBytes();
    group.assign(new StreamId(5, 0), new StreamGroup.Pending(Bytes.of("c"), 0, 1));
    assertThat(stream.sizeInBytes()).isGreaterThan(withGroup);
    group.removeConsumer(Bytes.of("c"));
    assertThat(stream.sizeInBytes()).isEqualTo(withGroup);
    stream.removeGroup(Bytes.of("g"));
    stream.trimToSize(0, false, 0);
    assertThat(stream.sizeInBytes()).isEqualTo(empty);
    assertThat(stream.isEmpty()).isFalse();
  }

  @Test
  void a_copy_is_independent_down_to_its_groups() {
    final RStream stream = filled(10);
    final StreamGroup group = new StreamGroup(new StreamId(3, 0), OptionalLong.of(3));
    group.assign(new StreamId(2, 0), new StreamGroup.Pending(Bytes.of("c"), 7, 2));
    stream.addGroup(Bytes.of("g"), group);
    final RStream copy = stream.copy();
    stream.remove(new StreamId(2, 0));
    group.acknowledge(new StreamId(2, 0));

    assertThat(copy.size()).isEqualTo(10);
    assertThat(copy.entriesAdded()).isEqualTo(10);
    assertThat(copy.group(Bytes.of("g")).orElseThrow().pending()).containsKey(new StreamId(2, 0));
  }

  @Test
  void a_pending_entry_belongs_to_one_consumer_at_a_time() {
    final StreamGroup group = new StreamGroup(StreamId.MIN, OptionalLong.empty());
    final StreamId id = new StreamId(1, 1);
    group.assign(id, new StreamGroup.Pending(Bytes.of("a"), 0, 1));
    group.assign(id, new StreamGroup.Pending(Bytes.of("b"), 0, 2));
    assertThat(group.pendingOf(Bytes.of("a"))).isEmpty();
    assertThat(group.pendingOf(Bytes.of("b"))).containsExactly(id);
    assertThat(group.removeConsumer(Bytes.of("a"))).isZero();
    assertThat(group.removeConsumer(Bytes.of("b"))).isEqualTo(1);
    assertThat(group.pending()).isEmpty();
    assertThat(group.acknowledge(id)).isFalse();
  }

  private static RStream filled(final int size) {
    final RStream stream = new RStream();
    for (int i = 1; i <= size; i++) {
      stream.append(new StreamId(i, 0), List.of(Bytes.of("f"), Bytes.of(i)));
    }
    return stream;
  }
}
