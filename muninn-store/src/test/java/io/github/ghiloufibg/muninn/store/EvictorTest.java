package io.github.ghiloufibg.muninn.store;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.store.bench.EvictionQualityReport;
import java.util.Random;
import org.junit.jupiter.api.Test;

class EvictorTest {

  private final MutableClock clock = new MutableClock();
  private final Keyspace keyspace = new Keyspace(2, EncodingLimits.DEFAULT, clock, new Random(1));
  private final Evictor evictor = new Evictor(keyspace);

  @Test
  void memory_stays_within_the_limit_under_sustained_writes() {
    final long limit = 100_000;
    evictor.setMaxBytes(limit);
    for (final EvictionPolicy policy :
        new EvictionPolicy[] {EvictionPolicy.ALLKEYS_LRU, EvictionPolicy.ALLKEYS_RANDOM}) {
      evictor.setPolicy(policy);
      for (int i = 0; i < 20_000; i++) {
        keyspace.db(i % 2).put(Bytes.of(i), RString.of(Bytes.of("value-" + i)));
        assertThat(evictor.makeRoom()).isTrue();
        assertThat(keyspace.usedBytes()).isLessThanOrEqualTo(limit);
      }
      assertThat(keyspace.db(0).size()).isPositive();
    }
  }

  @Test
  void nothing_is_evicted_without_a_policy_or_a_limit() {
    keyspace.db(0).put(Bytes.of("k"), RString.of(1));
    evictor.setPolicy(EvictionPolicy.ALLKEYS_LRU);
    assertThat(evictor.makeRoom()).isTrue();

    evictor.setMaxBytes(1);
    evictor.setPolicy(EvictionPolicy.NOEVICTION);
    assertThat(evictor.makeRoom()).isFalse();
    assertThat(keyspace.db(0).size()).isEqualTo(1);
  }

  @Test
  void lru_keeps_a_key_that_is_read_all_the_time() {
    evictor.setPolicy(EvictionPolicy.ALLKEYS_LRU);
    evictor.setMaxBytes(50_000);
    final Bytes hot = Bytes.of("hot");
    keyspace.db(0).put(hot, RString.of(1));
    for (int i = 0; i < 10_000; i++) {
      keyspace.db(0).put(Bytes.of(i), RString.of(i));
      assertThat(keyspace.db(0).find(hot)).isPresent();
      evictor.makeRoom();
    }
  }

  @Test
  void volatile_ttl_removes_only_keys_that_expire_and_soonest_first() {
    final Db db = keyspace.db(0);
    db.put(Bytes.of("forever"), RString.of(1));
    // Few enough keys for the pool to see them all, which makes the order exact.
    for (int i = 0; i < 4; i++) {
      db.put(Bytes.of("later" + i), RString.of(i));
      db.expireAt(Bytes.of("later" + i), clock.millis() + 100_000 + i);
    }
    db.put(Bytes.of("soon"), RString.of(1));
    db.expireAt(Bytes.of("soon"), clock.millis() + 10);
    evictor.setPolicy(EvictionPolicy.VOLATILE_TTL);

    evictor.setMaxBytes(keyspace.usedBytes() - 1);
    for (int i = 0; i < 20 && db.contains(Bytes.of("soon")); i++) {
      evictor.setMaxBytes(keyspace.usedBytes() - 1);
      evictor.makeRoom();
    }
    assertThat(db.contains(Bytes.of("soon"))).isFalse();

    evictor.setMaxBytes(1);
    assertThat(evictor.makeRoom()).isFalse();
    assertThat(db.keys(key -> true)).containsExactly(Bytes.of("forever"));
  }

  @Test
  void sampled_lru_comes_close_to_exact_lru_on_a_skewed_workload() {
    final EvictionQualityReport.HitRates rates =
        EvictionQualityReport.measure(10_000, 0.1, 100_000);

    assertThat(rates.sampledLru()).isGreaterThan(rates.random() + 0.02);
    assertThat(rates.exactLru() - rates.sampledLru()).isLessThan(0.03);
  }
}
