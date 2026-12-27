package io.github.ghiloufibg.muninn.server;

import io.github.ghiloufibg.muninn.client.MuninnClient;
import io.github.ghiloufibg.muninn.protocol.Resp;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.LongAdder;
import java.util.stream.Stream;

/** Measures write throughput and how much acknowledged data each durability setting exposes. */
public final class DurabilityReport {

  private static final int CLIENTS = 50;
  private static final Duration WARM_UP = Duration.ofSeconds(2);
  private static final Duration MEASURED = Duration.ofSeconds(5);
  private static final String VALUE = "x".repeat(100);

  private record Setting(String name, String unsavedField, List<String> settings) {}

  private DurabilityReport() {}

  public static void main(final String[] args) throws IOException, InterruptedException {
    // Unreported, so that the JIT compiler's warm-up does not count against the first setting.
    measure(new Setting("Warm-up", "rdb_changes_since_last_save", List.of()));
    System.out.println("| Setting | Writes per second | Most data at risk, in writes |");
    System.out.println("|---|---|---|");
    for (final Setting setting :
        List.of(
            new Setting("No persistence", "rdb_changes_since_last_save", List.of()),
            new Setting(
                "Snapshot every second", "rdb_changes_since_last_save", List.of("save", "1 1")),
            aof("no"),
            aof("everysec"),
            aof("always"))) {
      System.out.println(measure(setting));
    }
  }

  private static Setting aof(final String policy) {
    return new Setting(
        "Append-only file, `" + policy + "`",
        "aof_unsynced_bytes",
        List.of("appendonly", "yes", "appendfsync", policy));
  }

  private static String measure(final Setting setting) throws IOException, InterruptedException {
    final Path directory = Files.createTempDirectory("muninn-bench");
    final List<String> settings = new ArrayList<>(List.of("dir", directory.toString()));
    settings.addAll(setting.settings);
    try (ServerFixture fixture = ServerFixture.start(settings.toArray(String[]::new))) {
      final AtomicBoolean running = new AtomicBoolean(true);
      final LongAdder writes = new LongAdder();
      final List<Thread> writers = new ArrayList<>();
      for (int id = 0; id < CLIENTS; id++) {
        final MuninnClient client = fixture.connect();
        final String prefix = "key:" + id + ":";
        writers.add(Thread.ofVirtual().start(() -> write(client, prefix, running, writes)));
      }
      Thread.sleep(WARM_UP);
      writes.reset();
      final long start = System.nanoTime();
      final long exposed = watchExposure(fixture.connect(), setting.unsavedField);
      final double seconds = (System.nanoTime() - start) / 1e9;
      final double rate = writes.sum() / seconds;
      running.set(false);
      for (final Thread writer : writers) {
        writer.join();
      }
      return String.format("| %s | %,.0f | %,d |", setting.name, rate, exposed);
    } finally {
      try (Stream<Path> files = Files.walk(directory)) {
        files.sorted(Comparator.reverseOrder()).forEach(path -> path.toFile().delete());
      }
    }
  }

  private static void write(
      final MuninnClient client,
      final String prefix,
      final AtomicBoolean running,
      final LongAdder writes) {
    for (int i = 0; running.get(); i++) {
      client.call("SET", prefix + i % 1_000, VALUE);
      writes.increment();
    }
  }

  private static long watchExposure(final MuninnClient client, final String field)
      throws InterruptedException {
    final int bytesPerWrite = 150;
    final int divisor = field.endsWith("bytes") ? bytesPerWrite : 1;
    final long deadline = System.nanoTime() + MEASURED.toNanos();
    long most = 0;
    while (System.nanoTime() < deadline) {
      final Resp.BulkString info = (Resp.BulkString) client.call("INFO", "persistence");
      final long unsaved =
          info.value()
              .toString()
              .lines()
              .filter(line -> line.startsWith(field + ":"))
              .mapToLong(line -> Long.parseLong(line.substring(field.length() + 1)))
              .findFirst()
              .orElse(0);
      most = Math.max(most, unsaved / divisor);
      Thread.sleep(10);
    }
    return most;
  }
}
