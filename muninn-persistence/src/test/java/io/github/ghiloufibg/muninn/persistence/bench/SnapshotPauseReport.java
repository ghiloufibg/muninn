package io.github.ghiloufibg.muninn.persistence.bench;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.persistence.ChunkedBuffer;
import io.github.ghiloufibg.muninn.persistence.SnapshotEncoder;
import io.github.ghiloufibg.muninn.persistence.SnapshotFile;
import io.github.ghiloufibg.muninn.store.EncodingLimits;
import io.github.ghiloufibg.muninn.store.Keyspace;
import io.github.ghiloufibg.muninn.store.RString;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.InstantSource;
import java.util.Random;

/** Measures how long a snapshot blocks clients and how long the background write then takes. */
public final class SnapshotPauseReport {

  private static final int RUNS = 5;
  private static final int VALUE_BYTES = 100;

  private SnapshotPauseReport() {}

  public static void main(final String[] args) throws IOException {
    final Path directory = Files.createTempDirectory("muninn-bench");
    final SnapshotFile file = new SnapshotFile(directory.resolve("bench.muninn"));
    System.out.println("| Keys | File size | Pause | Background write | Load |");
    System.out.println("|---|---|---|---|---|");
    // The first round only warms up the JIT compiler.
    report(100_000, file, false);
    for (final int keys : new int[] {10_000, 100_000, 1_000_000}) {
      report(keys, file, true);
    }
    Files.delete(file.path());
    Files.delete(directory);
  }

  private static void report(final int keys, final SnapshotFile file, final boolean print)
      throws IOException {
    final Keyspace keyspace = filled(keys);
    double pause = Double.MAX_VALUE;
    double write = Double.MAX_VALUE;
    double load = Double.MAX_VALUE;
    for (int run = 0; run < RUNS; run++) {
      final long start = System.nanoTime();
      final ChunkedBuffer content = SnapshotEncoder.encode(keyspace);
      final long captured = System.nanoTime();
      file.write(content);
      final long written = System.nanoTime();
      file.load(empty());
      pause = Math.min(pause, millis(start, captured));
      write = Math.min(write, millis(captured, written));
      load = Math.min(load, millis(written, System.nanoTime()));
    }
    if (print) {
      System.out.printf(
          "| %,d | %.1f MB | %.1f ms | %.1f ms | %.0f ms |%n",
          keys, Files.size(file.path()) / 1e6, pause, write, load);
    }
  }

  private static double millis(final long from, final long to) {
    return (to - from) / 1e6;
  }

  private static Keyspace filled(final int keys) {
    final Keyspace keyspace = empty();
    final byte[] value = new byte[VALUE_BYTES];
    final Random random = new Random(1);
    for (int i = 0; i < keys; i++) {
      random.nextBytes(value);
      keyspace.db(0).put(Bytes.of("key:" + i), RString.of(Bytes.wrap(value.clone())));
    }
    return keyspace;
  }

  private static Keyspace empty() {
    return new Keyspace(1, EncodingLimits.DEFAULT, InstantSource.system(), new Random(1));
  }
}
