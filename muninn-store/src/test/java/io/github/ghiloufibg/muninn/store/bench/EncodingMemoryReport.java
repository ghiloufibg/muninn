package io.github.ghiloufibg.muninn.store.bench;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.store.EncodingLimits;
import io.github.ghiloufibg.muninn.store.RHash;
import io.github.ghiloufibg.muninn.store.RList;
import io.github.ghiloufibg.muninn.store.RSet;
import io.github.ghiloufibg.muninn.store.RSortedSet;
import io.github.ghiloufibg.muninn.store.RedisValue;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.function.Function;

/** Prints measured and estimated heap use per element for each encoding. Run it by hand. */
public final class EncodingMemoryReport {

  private static final int COLLECTIONS = 10_000;
  private static final int ENTRIES = 100;
  private static final EncodingLimits FULL = new EncodingLimits(0, 0, 0);

  private EncodingMemoryReport() {}

  public static void main(final String[] args) {
    System.out.println("| Collection | Encoding | Measured B/entry | Estimated B/entry |");
    System.out.println("|---|---|---|---|");
    for (final EncodingLimits limits : List.of(EncodingLimits.DEFAULT, FULL)) {
      report("List", limits, EncodingMemoryReport::list);
      report("Hash", limits, EncodingMemoryReport::hash);
      report("Set (integers)", limits, l -> set(l, ""));
      report("Set (strings)", limits, l -> set(l, "m"));
      report("Sorted set", limits, EncodingMemoryReport::sortedSet);
    }
  }

  private static void report(
      final String name,
      final EncodingLimits limits,
      final Function<EncodingLimits, RedisValue> factory) {
    final long before = usedHeap();
    final List<RedisValue> held = new ArrayList<>(COLLECTIONS);
    for (int i = 0; i < COLLECTIONS; i++) {
      held.add(factory.apply(limits));
    }
    final double measured = (usedHeap() - before) / (double) (COLLECTIONS * ENTRIES);
    final double estimated = held.getFirst().sizeInBytes() / (double) ENTRIES;
    System.out.printf(
        "| %s | %s | %.0f | %.0f |%n",
        name, held.getFirst().encoding().displayName(), measured, estimated);
  }

  private static RedisValue list(final EncodingLimits limits) {
    final RList list = new RList(limits);
    for (int i = 0; i < ENTRIES; i++) {
      list.addLast(Bytes.of("value:" + i));
    }
    return list;
  }

  private static RedisValue hash(final EncodingLimits limits) {
    final RHash hash = new RHash(limits);
    for (int i = 0; i < ENTRIES; i++) {
      hash.put(Bytes.of("field:" + i), Bytes.of("value:" + i));
    }
    return hash;
  }

  private static RedisValue set(final EncodingLimits limits, final String prefix) {
    final RSet set = new RSet(limits);
    for (int i = 0; i < ENTRIES; i++) {
      set.add(Bytes.of(prefix + i));
    }
    return set;
  }

  private static RedisValue sortedSet(final EncodingLimits limits) {
    final RSortedSet set = new RSortedSet(limits, new Random(1));
    for (int i = 0; i < ENTRIES; i++) {
      set.put(Bytes.of("member:" + i), i);
    }
    return set;
  }

  private static long usedHeap() {
    for (int i = 0; i < 3; i++) {
      System.gc();
    }
    final Runtime runtime = Runtime.getRuntime();
    return runtime.totalMemory() - runtime.freeMemory();
  }
}
