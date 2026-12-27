package io.github.ghiloufibg.muninn.server;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.ghiloufibg.muninn.client.MuninnClient;
import io.github.ghiloufibg.muninn.protocol.Resp;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;

/** Blocked and subscribed clients over real sockets. */
class WaitingClientsTest {

  @Test
  void hundreds_of_blocked_clients_do_not_hold_up_others() {
    final int waiters = 500;
    try (ServerFixture fixture = ServerFixture.start()) {
      final List<MuninnClient> blocked = new ArrayList<>();
      for (int i = 0; i < waiters; i++) {
        final MuninnClient client = fixture.connect();
        client.send("BLPOP", "jobs", "0");
        blocked.add(client);
      }
      final MuninnClient worker = fixture.connect();
      awaitInfo(worker, "blocked_clients:" + waiters);
      for (int i = 0; i < 5_000; i++) {
        assertThat(worker.call("INCR", "n")).isEqualTo(Resp.integer(i + 1));
      }

      for (int i = 0; i < waiters; i++) {
        worker.call("RPUSH", "jobs", "job" + i);
      }
      final Set<Resp> jobs = new HashSet<>();
      blocked.forEach(client -> jobs.add(client.read()));
      assertThat(jobs).hasSize(waiters);
      assertThat(worker.call("EXISTS", "jobs")).isEqualTo(Resp.integer(0));
    }
  }

  @Test
  void timeouts_are_answered_on_time() {
    try (ServerFixture fixture = ServerFixture.start()) {
      final MuninnClient client = fixture.connect();
      final long start = System.nanoTime();
      assertThat(client.call("BLPOP", "jobs", "0.02")).isEqualTo(Resp.NullReply.ARRAY);
      final Duration waited = Duration.ofNanos(System.nanoTime() - start);

      // The upper bound is below the 100 ms tick, which must not decide when a timeout ends.
      assertThat(waited).isBetween(Duration.ofMillis(20), Duration.ofMillis(90));
    }
  }

  @Test
  void a_slow_subscriber_is_dropped_without_affecting_a_fast_one() {
    final String payload = "x".repeat(20_000);
    final int messages = 2_000;
    try (ServerFixture fixture = ServerFixture.start("pubsub-output-limit", "1mb")) {
      final MuninnClient slow = fixture.connect();
      slow.call("SUBSCRIBE", "news");
      final MuninnClient fast = fixture.connect();
      fast.call("SUBSCRIBE", "news");
      final MuninnClient publisher = fixture.connect();

      for (int i = 0; i < messages; i++) {
        publisher.call("PUBLISH", "news", payload);
        fast.read();
      }
      awaitInfo(publisher, "connected_clients:2");
      assertThat(publisher.call("PUBLISH", "news", "last")).isEqualTo(Resp.integer(1));
      assertThat(fast.read().toString()).contains("last");
    }
  }

  @Test
  void a_subscriber_receives_messages_in_order_while_sending_nothing() {
    final int messages = 5_000;
    try (ServerFixture fixture = ServerFixture.start()) {
      final MuninnClient subscriber = fixture.connect();
      subscriber.call("SUBSCRIBE", "numbers");
      final CompletableFuture<List<String>> received =
          CompletableFuture.supplyAsync(
              () -> {
                final List<String> payloads = new ArrayList<>();
                for (int i = 0; i < messages; i++) {
                  final Resp.ArrayReply message = (Resp.ArrayReply) subscriber.read();
                  payloads.add(((Resp.BulkString) message.elements().getLast()).value().toString());
                }
                return payloads;
              });
      final MuninnClient publisher = fixture.connect();
      final List<String> sent = new ArrayList<>();
      for (int i = 0; i < messages; i++) {
        publisher.call("PUBLISH", "numbers", Integer.toString(i));
        sent.add(Integer.toString(i));
      }
      assertThat(received.join()).isEqualTo(sent);
    }
  }

  private static void awaitInfo(final MuninnClient client, final String expected) {
    final long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
    while (!client.call("INFO", "clients").toString().contains(expected)) {
      assertThat(System.nanoTime()).as("waiting for " + expected).isLessThan(deadline);
      Thread.onSpinWait();
    }
  }
}
