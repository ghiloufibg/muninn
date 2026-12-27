package io.github.ghiloufibg.muninn.store.bench;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.store.Db;
import io.github.ghiloufibg.muninn.store.EncodingLimits;
import io.github.ghiloufibg.muninn.store.EvictionPolicy;
import io.github.ghiloufibg.muninn.store.Evictor;
import io.github.ghiloufibg.muninn.store.Keyspace;
import io.github.ghiloufibg.muninn.store.RString;
import java.time.InstantSource;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Random;

/** Compares cache hit rates of sampled LRU, exact LRU and random eviction on a Zipf workload. */
public final class EvictionQualityReport {

  /** Fractions of reads served from memory. */
  public record HitRates(double sampledLru, double exactLru, double random) {}

  private EvictionQualityReport() {}

  public static void main(final String[] args) {
    System.out.println("| Cache size | Exact LRU | Sampled LRU | Random |");
    System.out.println("|---|---|---|---|");
    for (final double share : new double[] {0.01, 0.05, 0.1, 0.25, 0.5}) {
      final HitRates rates = measure(100_000, share, 1_000_000);
      System.out.printf(
          "| %.0f%% of keys | %.1f%% | %.1f%% | %.1f%% |%n",
          share * 100, rates.exactLru * 100, rates.sampledLru * 100, rates.random * 100);
    }
  }

  /** The cached share decides how many keys fit in memory at once. */
  public static HitRates measure(final int keys, final double cachedShare, final int reads) {
    final int[] workload = zipf(keys, reads);
    final int capacity = (int) (keys * cachedShare);
    return new HitRates(
        hitRate(EvictionPolicy.ALLKEYS_LRU, workload, capacity),
        exactLruHitRate(workload, capacity),
        hitRate(EvictionPolicy.ALLKEYS_RANDOM, workload, capacity));
  }

  private static double hitRate(
      final EvictionPolicy policy, final int[] workload, final int capacity) {
    final Keyspace keyspace =
        new Keyspace(1, EncodingLimits.DEFAULT, InstantSource.system(), new Random(1));
    final Db db = keyspace.db(0);
    final Evictor evictor = new Evictor(keyspace);
    evictor.setPolicy(policy);
    // Fixed-width keys cost the same, so a byte limit is also a limit on the number of keys.
    db.put(key(0), RString.of(0));
    evictor.setMaxBytes(keyspace.usedBytes() * capacity);
    int hits = 0;
    for (final int id : workload) {
      if (db.find(key(id)).isPresent()) {
        hits++;
      } else {
        db.put(key(id), RString.of(id));
        evictor.makeRoom();
      }
    }
    return (double) hits / workload.length;
  }

  private static double exactLruHitRate(final int[] workload, final int capacity) {
    final Map<Integer, Boolean> cache = new LinkedHashMap<>(capacity, 0.75f, true);
    int hits = 0;
    for (final int id : workload) {
      if (cache.get(id) != null) {
        hits++;
      } else {
        cache.put(id, true);
        if (cache.size() > capacity) {
          cache.remove(cache.keySet().iterator().next());
        }
      }
    }
    return (double) hits / workload.length;
  }

  private static Bytes key(final int id) {
    return Bytes.of(String.format("key:%08d", id));
  }

  /** Key n is read in proportion to 1 / n. */
  private static int[] zipf(final int keys, final int reads) {
    final double[] cumulative = new double[keys];
    double total = 0;
    for (int i = 0; i < keys; i++) {
      total += 1.0 / (i + 1);
      cumulative[i] = total;
    }
    final Random random = new Random(17);
    final int[] workload = new int[reads];
    for (int i = 0; i < reads; i++) {
      final int found = Arrays.binarySearch(cumulative, random.nextDouble() * total);
      workload[i] = Math.min(keys - 1, found < 0 ? -(found + 1) : found);
    }
    return workload;
  }
}
