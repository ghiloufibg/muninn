package io.github.ghiloufibg.muninn.server;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.ghiloufibg.muninn.client.MuninnClient;
import io.github.ghiloufibg.muninn.protocol.Resp;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.locks.LockSupport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Mixes every feature under load, then checks that nothing leaked and that the log agrees with
 * memory. Run it for longer with {@code -Dmuninn.soak.seconds=60}.
 */
class SoakTest {

  private static final Duration DURATION =
      Duration.ofSeconds(Integer.getInteger("muninn.soak.seconds", 3));
  private static final int WORKERS = 24;

  @TempDir private Path directory;

  @Test
  void nothing_leaks_or_diverges_under_mixed_load()
      throws InterruptedException, ExecutionException, IOException {
    final String before;
    try (ServerFixture fixture = start();
        CuttableProxy network = new CuttableProxy(fixture.server().port());
        ServerFixture replica = ServerFixture.start("replicaof", "127.0.0.1 " + network.port())) {
      final long deadline = System.nanoTime() + DURATION.toNanos();
      try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
        final List<Future<?>> workers = new ArrayList<>();
        for (int id = 0; id < WORKERS; id++) {
          final int seed = id;
          workers.add(executor.submit(() -> work(fixture, seed, deadline)));
        }
        workers.add(executor.submit(() -> cutRepeatedly(network, deadline)));
        for (final Future<?> worker : workers) {
          worker.get();
        }
      }
      final MuninnClient client = fixture.connect();
      awaitOnlyClient(client);
      assertThat(info(client, "evicted_keys")).isPositive();
      assertThat(info(client, "expired_keys")).isPositive();
      assertThat(info(client, "blocked_clients")).isZero();
      assertThat(info(client, "pubsub_channels")).isZero();
      assertThat(info(client, "pubsub_patterns")).isZero();
      before = RandomCommands.dump(client);
      assertThat(before).contains("BulkString");
      final MuninnClient reader = replica.connect();
      ReplicationTest.await(
          () ->
              info(reader, "slave_repl_offset") == info(client, "master_repl_offset")
                  && RandomCommands.dump(reader).equals(RandomCommands.dump(client)));
    }
    try (ServerFixture fixture = start()) {
      final MuninnClient client = fixture.connect();
      assertThat(RandomCommands.dump(client)).isEqualTo(before);
      client.call("FLUSHALL");
      assertThat(info(client, "used_memory")).isZero();
      assertThat(info(client, "off_heap_used")).isZero();
    }
  }

  private static void cutRepeatedly(final CuttableProxy network, final long deadline) {
    while (System.nanoTime() < deadline) {
      LockSupport.parkNanos(Duration.ofMillis(700).toNanos());
      network.cut();
    }
  }

  private ServerFixture start() {
    return ServerFixture.start(
        "dir",
        directory.toString(),
        "appendonly",
        "yes",
        "save",
        "1 100",
        "off-heap-min-length",
        "4",
        "maxmemory",
        "100kb",
        "maxmemory-policy",
        "allkeys-lru",
        "auto-aof-rewrite-min-size",
        "256kb");
  }

  private static void work(final ServerFixture fixture, final int seed, final long deadline) {
    final Random random = new Random(seed);
    final RandomCommands commands = new RandomCommands(seed);
    while (System.nanoTime() < deadline) {
      try (MuninnClient client = fixture.connect()) {
        for (int i = 0; i < 200; i++) {
          step(client, commands, random);
        }
        leaveAbruptly(client, random);
      }
    }
  }

  private static void step(
      final MuninnClient client, final RandomCommands commands, final Random random) {
    switch (random.nextInt(20)) {
      case 0 -> {
        call(client, "WATCH", "s1", "l1");
        call(client, "MULTI");
        call(client, commands.next());
        call(client, commands.next());
        call(client, "EXEC");
      }
      case 1 -> call(client, "BLPOP", "l1", "l2", "0.001");
      case 2 -> call(client, "PUBLISH", "news", "x".repeat(100));
      case 3 -> call(client, "SET", "s" + random.nextInt(6), "short", "PX", "2");
      default -> call(client, commands.next());
    }
  }

  private static void call(final MuninnClient client, final String... command) {
    assertThat(client.call(command)).asString().doesNotContain("internal error");
  }

  /** Disconnects while blocked, subscribed, or in the middle of a transaction. */
  private static void leaveAbruptly(final MuninnClient client, final Random random) {
    switch (random.nextInt(4)) {
      case 0 -> client.send("BLPOP", "never", "0");
      case 1 -> client.send("SUBSCRIBE", "news");
      case 2 -> client.send("PSUBSCRIBE", "n*");
      default -> client.send("MULTI");
    }
  }

  private static void awaitOnlyClient(final MuninnClient client) throws InterruptedException {
    while (info(client, "connected_clients") > 1 + info(client, "connected_slaves")) {
      Thread.sleep(5);
    }
  }

  private static long info(final MuninnClient client, final String field) {
    return ((Resp.BulkString) client.call("INFO"))
        .value()
        .toString()
        .lines()
        .filter(line -> line.startsWith(field + ":"))
        .mapToLong(line -> Long.parseLong(line.substring(field.length() + 1)))
        .findFirst()
        .orElseThrow();
  }
}
