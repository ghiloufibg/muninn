package io.github.ghiloufibg.muninn.store;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.ghiloufibg.muninn.core.Bytes;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class ExpiryTest {

  private static final Bytes KEY = Bytes.of("key");

  private final MutableClock clock = new MutableClock();
  private final Keyspace keyspace = new Keyspace(2, EncodingLimits.DEFAULT, clock, new Random(1));
  private final Db db = keyspace.db(0);

  @Test
  void a_key_disappears_exactly_at_its_expiry() {
    db.put(KEY, RString.of(1));
    db.expireAt(KEY, clock.millis() + 100);

    clock.advance(99);
    assertThat(db.contains(KEY)).isTrue();
    clock.advance(1);
    assertThat(db.contains(KEY)).isFalse();
    assertThat(db.size()).isZero();
    assertThat(keyspace.usedBytes()).isZero();
  }

  @Test
  void expired_keys_are_hidden_from_listings_before_they_are_reclaimed() {
    db.put(KEY, RString.of(1));
    db.expireAt(KEY, clock.millis() + 1);
    clock.advance(1);

    assertThat(db.keys(key -> true)).isEmpty();
    assertThat(db.randomKey()).isEmpty();
  }

  @Test
  void an_expiry_in_the_past_removes_the_key_at_once() {
    db.put(KEY, RString.of(1));

    assertThat(db.expireAt(KEY, clock.millis())).isTrue();
    assertThat(db.size()).isZero();
    assertThat(db.expireAt(KEY, clock.millis() + 1)).isFalse();
  }

  @Test
  void persist_and_removal_drop_the_expiry() {
    db.put(KEY, RString.of(1));
    db.expireAt(KEY, clock.millis() + 10);
    assertThat(db.persist(KEY)).isTrue();
    assertThat(db.persist(KEY)).isFalse();
    db.expireAt(KEY, clock.millis() + 10);
    db.remove(KEY);
    db.put(KEY, RString.of(2));

    clock.advance(100);
    assertThat(db.contains(KEY)).isTrue();
    assertThat(db.expiryCount()).isZero();
  }

  @Test
  void rename_carries_the_expiry() {
    db.put(KEY, RString.of(1));
    db.expireAt(KEY, clock.millis() + 10);
    db.rename(KEY, Bytes.of("other"));

    assertThat(db.expiryOf(Bytes.of("other"))).hasValue(clock.millis() + 10);
  }

  @Test
  void expiry_changes_the_version_but_is_not_a_mutation() {
    db.put(KEY, RString.of(1));
    db.expireAt(KEY, clock.millis() + 10);
    final long mutations = keyspace.mutations();
    clock.advance(10);

    assertThat(db.versionOf(KEY)).isEqualTo(Db.ABSENT_VERSION);
    assertThat(keyspace.mutations()).isEqualTo(mutations);
  }

  @Test
  void removals_are_reported_once_each() {
    final List<Bytes> removed = new ArrayList<>();
    keyspace.onChange(
        (_, key, change) -> {
          if (change == ChangeListener.Change.EXPIRED) {
            removed.add(key);
          }
        });
    db.put(KEY, RString.of(1));
    db.expireAt(KEY, clock.millis() + 10);
    clock.advance(10);
    db.find(KEY);
    db.find(KEY);

    assertThat(removed).containsExactly(KEY);
  }

  @Test
  void suspended_expiry_keeps_overdue_keys_visible() {
    keyspace.setExpiryMode(ExpiryMode.IGNORE);
    db.put(KEY, RString.of(1));
    assertThat(db.expireAt(KEY, clock.millis() - 1)).isTrue();
    assertThat(db.contains(KEY)).isTrue();

    keyspace.setExpiryMode(ExpiryMode.REMOVE);
    assertThat(db.contains(KEY)).isFalse();
  }

  @Test
  void the_active_cycle_reclaims_keys_nobody_reads() {
    fillWithExpiringKeys(10_000);
    keyspace.db(1).put(KEY, RString.of(1));
    clock.advance(10);

    final ExpiryCycle cycle = new ExpiryCycle(keyspace, () -> 0);
    for (int i = 0; i < 10; i++) {
      cycle.run(Duration.ofMillis(1));
    }

    // The last few percent are left to later cycles, once most of a sample is still alive.
    assertThat(db.size()).isLessThan(100);
    assertThat(keyspace.db(1).size()).isEqualTo(1);
  }

  @Test
  void mass_expiry_never_exceeds_the_time_budget() {
    fillWithExpiringKeys(10_000);
    clock.advance(10);
    // Each look at the clock costs 1 ms, so a 5 ms budget allows at most five samples.
    final AtomicLong ticks = new AtomicLong();
    final ExpiryCycle cycle = new ExpiryCycle(keyspace, () -> ticks.addAndGet(1_000_000));

    cycle.run(Duration.ofMillis(5));

    assertThat(db.size()).isBetween(9_900, 9_999);
  }

  private void fillWithExpiringKeys(final int count) {
    for (int i = 0; i < count; i++) {
      db.put(Bytes.of(i), RString.of(i));
      db.expireAt(Bytes.of(i), clock.millis() + 10);
    }
  }
}
