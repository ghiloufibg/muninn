package io.github.ghiloufibg.muninn.store;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.core.exception.MuninnTypeException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class RStringTest {

  private static final Bytes KEY = Bytes.of("k");

  private record HandedOut(Bytes bytes, byte[] contentThen) {}

  private final Keyspace keyspace =
      new Keyspace(1, EncodingLimits.DEFAULT, () -> Instant.EPOCH, new Random(1));
  private final Db db = keyspace.db(0);

  @AfterEach
  void close() {
    keyspace.close();
  }

  @Test
  void changes_in_place_match_copying_on_the_heap() {
    changeRandomly();
  }

  @Test
  void changes_in_place_match_copying_outside_the_heap() {
    keyspace.storeOffHeap(100);
    changeRandomly();
    db.remove(KEY);
    assertThat(keyspace.offHeapUsedBytes()).isZero();
  }

  private void changeRandomly() {
    final Random random = new Random(3);
    final List<HandedOut> handedOut = new ArrayList<>();
    byte[] expected = new byte[0];
    for (int step = 0; step < 20_000; step++) {
      switch (random.nextInt(8)) {
        case 0, 1, 2 -> {
          final byte[] data = new byte[random.nextInt(1, 12)];
          random.nextBytes(data);
          final int index = random.nextInt(expected.length + 10);
          expected = Arrays.copyOf(expected, Math.max(expected.length, index + data.length));
          System.arraycopy(data, 0, expected, index, data.length);
          final RString string = db.edit(KEY, index + data.length);
          string.write(index, Bytes.wrap(data));
          db.put(KEY, string);
        }
        case 3, 4 -> {
          final int index = random.nextInt(expected.length + 1);
          expected = Arrays.copyOf(expected, Math.max(expected.length, index + 1));
          expected[index] = (byte) step;
          final RString string = db.edit(KEY, index + 1);
          string.setByte(index, (byte) step);
          db.put(KEY, string);
        }
        case 5 -> {
          final Bytes bytes = stored().bytes();
          handedOut.add(new HandedOut(bytes, bytes.array().clone()));
        }
        case 6 -> {
          final int from = random.nextInt(expected.length + 1);
          assertThat(stored().slice(from, expected.length).array())
              .isEqualTo(Arrays.copyOfRange(expected, from, expected.length));
          if (expected.length >= from + Long.BYTES) {
            final long value = stored().longAt(from);
            assertThat((byte) (value >>> 56)).isEqualTo(expected[from]);
            assertThat((byte) value).isEqualTo(expected[from + 7]);
          }
        }
        default -> {
          if (random.nextInt(100) == 0) {
            db.remove(KEY);
            expected = new byte[0];
          }
        }
      }
      assertThat(stored().length()).isEqualTo(expected.length);
      assertThat(stored().copy(expected.length)).isEqualTo(expected);
    }
    assertThat(handedOut)
        .allSatisfy(each -> assertThat(each.bytes().array()).isEqualTo(each.contentThen()));
  }

  @Test
  void only_the_first_of_several_changes_copies_the_string() {
    db.put(KEY, RString.of(Bytes.wrap(new byte[1_000])));
    changeByte(5);
    final RString changed = stored();
    changeByte(6);
    assertThat(stored()).isSameAs(changed);
    assertThat(changed.byteAt(5)).isEqualTo((byte) 1);

    keyspace.storeOffHeap(100);
    changeByte(7);
    final RString outside = stored();
    assertThat(outside).isNotSameAs(changed);
    changeByte(8);
    assertThat(stored()).isSameAs(outside);
    assertThat(outside.byteAt(7)).isEqualTo((byte) 1);
  }

  @Test
  void a_string_that_grows_repeatedly_is_accounted_with_its_spare_room() {
    db.put(KEY, RString.of(Bytes.wrap(new byte[1_000])));
    final long before = keyspace.usedBytes();
    db.put(KEY, db.edit(KEY, 1_001));
    assertThat(keyspace.usedBytes()).isBetween(before, before + 100);
    db.put(KEY, db.edit(KEY, 1_002));
    assertThat(keyspace.usedBytes()).isGreaterThan(before + 200);
    final long withRoom = keyspace.usedBytes();
    db.put(KEY, db.edit(KEY, 1_200));
    assertThat(keyspace.usedBytes()).isEqualTo(withRoom);
    assertThat(stored().copy(1_200)).isEqualTo(new byte[1_200]);
    db.remove(KEY);
    assertThat(keyspace.usedBytes()).isZero();
  }

  @Test
  void digits_written_one_by_one_become_an_integer() {
    for (final int offHeapFrom : List.of(Integer.MAX_VALUE, 1)) {
      keyspace.storeOffHeap(offHeapFrom);
      for (int i = 0; i < 5; i++) {
        final RString string = db.edit(KEY, i + 1);
        string.setByte(i, (byte) ('1' + i));
        db.put(KEY, string);
      }
      assertThat(stored().asLong()).hasValue(12_345);
      assertThat(stored().encoding()).isEqualTo(Encoding.INT);
      db.remove(KEY);
    }
  }

  @Test
  void other_types_cannot_be_edited() {
    final RList list = new RList(EncodingLimits.DEFAULT);
    list.addLast(KEY);
    db.put(KEY, list);
    assertThatThrownBy(() -> db.edit(KEY, 1)).isInstanceOf(MuninnTypeException.class);
  }

  private void changeByte(final int index) {
    final RString string = db.edit(KEY, 0);
    string.setByte(index, (byte) 1);
    db.put(KEY, string);
  }

  private RString stored() {
    return db.find(KEY, RString.class).orElse(RString.EMPTY);
  }
}
