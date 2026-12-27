package io.github.ghiloufibg.muninn.store;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.ghiloufibg.muninn.core.Bytes;
import java.time.InstantSource;
import java.util.Random;
import org.junit.jupiter.api.Test;

class DbTest {

  private static final Bytes KEY = Bytes.of("key");

  private final Keyspace keyspace =
      new Keyspace(2, EncodingLimits.DEFAULT, InstantSource.system(), new Random(1));
  private final Db db = keyspace.db(0);

  @Test
  void stored_value_is_found_until_removed() {
    db.put(KEY, RString.of(Bytes.of("value")));

    assertThat(db.find(KEY, RString.class).orElseThrow().bytes()).isEqualTo(Bytes.of("value"));
    assertThat(db.remove(KEY)).isTrue();
    assertThat(db.remove(KEY)).isFalse();
    assertThat(db.find(KEY)).isEmpty();
  }

  @Test
  void databases_are_isolated() {
    db.put(KEY, RString.of(1));

    assertThat(keyspace.db(1).contains(KEY)).isFalse();
    assertThat(keyspace.db(1).size()).isZero();
  }

  @Test
  void integers_use_the_int_encoding_and_keep_their_text() {
    assertThat(RString.of(Bytes.of("42")).encoding()).isEqualTo(Encoding.INT);
    assertThat(RString.of(Bytes.of("42")).bytes()).isEqualTo(Bytes.of("42"));
    assertThat(RString.of(Bytes.of("042")).encoding()).isEqualTo(Encoding.RAW);
    assertThat(RString.of(Bytes.of("042")).bytes()).isEqualTo(Bytes.of("042"));
  }

  @Test
  void version_changes_on_every_write_and_after_recreation() {
    assertThat(db.versionOf(KEY)).isEqualTo(Db.ABSENT_VERSION);
    db.put(KEY, RString.of(1));
    final long first = db.versionOf(KEY);
    db.put(KEY, RString.of(1));
    final long second = db.versionOf(KEY);
    db.remove(KEY);
    db.put(KEY, RString.of(1));

    assertThat(second).isNotEqualTo(first);
    assertThat(db.versionOf(KEY)).isNotIn(first, second, Db.ABSENT_VERSION);
  }

  @Test
  void memory_accounting_returns_to_zero() {
    db.put(KEY, RString.of(Bytes.of("x".repeat(100))));
    final long large = keyspace.usedBytes();
    db.put(KEY, RString.of(Bytes.of("x")));

    assertThat(large).isGreaterThan(100);
    assertThat(large - keyspace.usedBytes()).isEqualTo(99);

    db.remove(KEY);
    assertThat(keyspace.usedBytes()).isZero();

    db.put(KEY, RString.of(1));
    db.clear();
    assertThat(keyspace.usedBytes()).isZero();
  }

  @Test
  void only_effective_changes_count_as_mutations() {
    db.remove(KEY);
    db.clear();
    assertThat(keyspace.mutations()).isZero();

    db.put(KEY, RString.of(1));
    db.remove(KEY);
    assertThat(keyspace.mutations()).isEqualTo(2);
  }

  @Test
  void rename_moves_the_value_over_the_target() {
    db.put(KEY, RString.of(1));
    db.put(Bytes.of("target"), RString.of(2));
    db.rename(KEY, Bytes.of("target"));

    assertThat(db.contains(KEY)).isFalse();
    assertThat(db.find(Bytes.of("target"), RString.class).orElseThrow().asLong()).hasValue(1);

    db.rename(Bytes.of("target"), Bytes.of("target"));
    assertThat(db.contains(Bytes.of("target"))).isTrue();
  }

  @Test
  void keys_and_random_key_reflect_the_contents() {
    assertThat(db.randomKey()).isEmpty();
    db.put(KEY, RString.of(1));
    db.put(Bytes.of("other"), RString.of(2));

    assertThat(db.keys(key -> key.length() == 3)).containsExactly(KEY);
    assertThat(db.randomKey()).isPresent();
  }
}
