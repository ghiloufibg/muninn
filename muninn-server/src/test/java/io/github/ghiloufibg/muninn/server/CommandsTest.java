package io.github.ghiloufibg.muninn.server;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.ghiloufibg.muninn.client.MuninnClient;
import io.github.ghiloufibg.muninn.protocol.Resp;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class CommandsTest {

  private static final Resp WRONG_TYPE =
      Resp.error("WRONGTYPE", "Operation against a key holding the wrong kind of value");

  private final ServerFixture fixture = ServerFixture.start();
  private final MuninnClient client = fixture.connect();

  @AfterEach
  void closeServer() {
    fixture.close();
  }

  @Test
  void scanning_returns_every_key_in_small_steps() {
    final int keys = 3_000;
    for (int i = 0; i < keys; i++) {
      client.call("SET", "key:" + i, "v");
    }
    final Set<Resp> seen = new HashSet<>();
    String cursor = "0";
    do {
      final List<Resp> reply = ((Resp.ArrayReply) client.call("SCAN", cursor)).elements();
      cursor = ((Resp.BulkString) reply.get(0)).value().toString();
      final List<Resp> batch = ((Resp.ArrayReply) reply.get(1)).elements();
      assertThat(batch).hasSizeLessThan(100);
      seen.addAll(batch);
    } while (!cursor.equals("0"));

    assertThat(seen).hasSize(keys);
  }

  @Test
  void concurrent_increments_are_never_lost() throws InterruptedException, ExecutionException {
    final int clients = 100;
    final int increments = 1_000;
    try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
      final List<Future<?>> running = new ArrayList<>();
      for (int i = 0; i < clients; i++) {
        final MuninnClient each = fixture.connect();
        running.add(
            executor.submit(
                () -> {
                  for (int n = 0; n < increments; n++) {
                    each.call("INCR", "counter");
                  }
                }));
      }
      for (final Future<?> future : running) {
        future.get();
      }
    }

    assertThat(client.call("GET", "counter")).isEqualTo(Resp.bulk("100000"));
  }

  @Test
  void every_type_rejects_commands_of_another_type() {
    client.call("SET", "string", "x");
    client.call("RPUSH", "list", "x");

    for (final String[] command :
        List.of(
            new String[] {"GET", "list"},
            new String[] {"INCR", "list"},
            new String[] {"LPUSH", "string", "x"},
            new String[] {"HSET", "string", "f", "v"},
            new String[] {"SADD", "string", "m"},
            new String[] {"ZADD", "string", "1", "m"})) {
      assertThat(client.call(command)).as(command[0]).isEqualTo(WRONG_TYPE);
    }
  }

  @Test
  void failed_commands_leave_no_empty_keys_behind() {
    client.call("HSET", "h", "f", "text");
    client.call("HINCRBY", "h", "f", "1");
    client.call("ZADD", "z", "XX", "1", "m");
    client.call("LPUSHX", "l", "x");

    assertThat(client.call("DBSIZE")).isEqualTo(Resp.integer(1));
  }

  @Test
  void selected_database_belongs_to_the_connection() {
    final MuninnClient other = fixture.connect();
    client.call("SELECT", "3");
    client.call("SET", "k", "v");

    assertThat(other.call("GET", "k")).isEqualTo(Resp.NullReply.BULK);
    other.call("SELECT", "3");
    assertThat(other.call("GET", "k")).isEqualTo(Resp.bulk("v"));
  }

  @Test
  void random_members_are_distinct_unless_the_count_is_negative() {
    client.call("SADD", "s", "a", "b", "c", "d");

    final Resp.ArrayReply distinct = (Resp.ArrayReply) client.call("SRANDMEMBER", "s", "3");
    assertThat(distinct.elements()).hasSize(3).doesNotHaveDuplicates();
    final Resp.ArrayReply repeated = (Resp.ArrayReply) client.call("SRANDMEMBER", "s", "-20");
    assertThat(repeated.elements()).hasSize(20);
    assertThat(client.call("SCARD", "s")).isEqualTo(Resp.integer(4));
  }

  @Test
  void info_reports_live_figures() {
    client.call("SET", "k", "v");

    final String info = ((Resp.BulkString) client.call("INFO")).value().toString();
    assertThat(info).contains("connected_clients:1", "db0:keys=1", "used_memory:");
    final String memory = ((Resp.BulkString) client.call("INFO", "memory")).value().toString();
    assertThat(memory).startsWith("# Memory").doesNotContain("connected_clients");
  }

  @Test
  void config_reads_all_settings_but_updates_only_some() {
    assertThat(client.call("CONFIG", "GET", "maxmemory"))
        .isEqualTo(Resp.array(Resp.bulk("maxmemory"), Resp.bulk("0")));
    assertThat(client.call("CONFIG", "SET", "maxmemory", "100mb")).isEqualTo(Resp.OK);
    assertThat(client.call("CONFIG", "GET", "maxmem*y"))
        .isEqualTo(
            Resp.array(
                Resp.bulk("maxmemory"),
                Resp.bulk("100mb"),
                Resp.bulk("maxmemory-policy"),
                Resp.bulk("noeviction")));

    for (final String[] invalid :
        List.of(
            new String[] {"CONFIG", "SET", "maxmemory", "lots"},
            new String[] {"CONFIG", "SET", "maxmemory-policy", "lfu"},
            new String[] {"CONFIG", "SET", "port", "1"},
            new String[] {"CONFIG", "SET", "nope", "1"})) {
      assertThat(client.call(invalid)).isInstanceOf(Resp.ErrorReply.class);
    }
    assertThat(client.call("INFO", "memory")).asString().contains("maxmemory:104857600");
  }

  @Test
  void transactions_of_different_clients_never_interleave()
      throws InterruptedException, ExecutionException {
    final int clients = 20;
    final int rounds = 200;
    try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
      final List<Future<?>> running = new ArrayList<>();
      for (int i = 0; i < clients; i++) {
        final MuninnClient each = fixture.connect();
        running.add(
            executor.submit(
                () -> {
                  for (int round = 0; round < rounds; round++) {
                    each.call("MULTI");
                    each.call("INCR", "a");
                    each.call("INCR", "b");
                    final Resp.ArrayReply replies = (Resp.ArrayReply) each.call("EXEC");
                    assertThat(replies.elements().get(0)).isEqualTo(replies.elements().get(1));
                  }
                }));
      }
      for (final Future<?> future : running) {
        future.get();
      }
    }
    assertThat(client.call("GET", "a")).isEqualTo(Resp.bulk(Integer.toString(clients * rounds)));
  }

  @Test
  void optimistic_locking_loses_no_update() throws InterruptedException, ExecutionException {
    final int clients = 10;
    final int updates = 50;
    client.call("SET", "balance", "0");
    try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
      final List<Future<?>> running = new ArrayList<>();
      for (int i = 0; i < clients; i++) {
        final MuninnClient each = fixture.connect();
        running.add(
            executor.submit(
                () -> {
                  for (int done = 0; done < updates; ) {
                    each.call("WATCH", "balance");
                    final Resp.BulkString read = (Resp.BulkString) each.call("GET", "balance");
                    final int next = Integer.parseInt(read.value().toString()) + 1;
                    each.call("MULTI");
                    each.call("SET", "balance", Integer.toString(next));
                    done += each.call("EXEC") == Resp.NullReply.ARRAY ? 0 : 1;
                  }
                }));
      }
      for (final Future<?> future : running) {
        future.get();
      }
    }
    assertThat(client.call("GET", "balance"))
        .isEqualTo(Resp.bulk(Integer.toString(clients * updates)));
  }
}
