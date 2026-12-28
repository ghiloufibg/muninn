package io.github.ghiloufibg.muninn.server;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.ghiloufibg.muninn.client.MuninnClient;
import io.github.ghiloufibg.muninn.protocol.Resp;
import io.github.ghiloufibg.muninn.store.ExpiryMode;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ReplicationTest {

  private static final Duration PATIENCE = Duration.ofSeconds(20);

  @TempDir private Path directory;
  private final ServerFixture primary = ServerFixture.start("repl-backlog-size", "100kb");
  private final MuninnClient writer = primary.connect();

  @AfterEach
  void closePrimary() {
    primary.close();
  }

  @Test
  void waiting_for_replicas_ends_once_they_have_every_write() throws InterruptedException {
    try (ServerFixture replica = replicaOf(primary.server().port())) {
      final MuninnClient reader = replica.connect();
      awaitInSync(reader);
      for (int i = 0; i < 20; i++) {
        final String value = Integer.toString(i);
        writer.call("SET", "k", value);
        final long start = System.nanoTime();
        assertThat(writer.call("WAIT", "1", "0")).isEqualTo(Resp.integer(1));
        // Regular reports come once per second, so this shows that one was asked for.
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofMillis(500));
        assertThat(reader.call("GET", "k")).isEqualTo(Resp.bulk(value));
      }
      assertThat(reader.call("WAIT", "0", "0")).asString().contains("replica");
    }
  }

  @Test
  void waiting_for_more_replicas_than_there_are_times_out_without_stopping_others()
      throws InterruptedException {
    try (ServerFixture replica = replicaOf(primary.server().port())) {
      awaitInSync(replica.connect());
      writer.call("SET", "k", "v");
      final MuninnClient waiting = primary.connect();
      final Thread waiter =
          Thread.ofVirtual()
              .start(() -> assertThat(waiting.call("WAIT", "2", "400")).isEqualTo(Resp.integer(1)));
      await(() -> info(writer, "blocked_clients").equals("1"));
      assertThat(writer.call("SET", "k", "w")).isEqualTo(Resp.OK);
      waiter.join();
      assertThat(info(writer, "blocked_clients")).isEqualTo("0");
    }
  }

  @Test
  void a_replica_gets_existing_data_and_then_every_change() throws InterruptedException {
    final RandomCommands commands = new RandomCommands(1);
    run(commands, 2_000);
    writer.call("SELECT", "3");
    writer.call("SET", "elsewhere", "1", "EX", "1000");
    writer.call("SELECT", "0");
    try (ServerFixture replica = replicaOf(primary.server().port())) {
      final MuninnClient reader = replica.connect();
      awaitInSync(reader);
      assertSameData(reader);

      run(commands, 2_000);
      writer.call("SELECT", "3");
      writer.call("INCR", "elsewhere");
      writer.call("SELECT", "0");
      awaitInSync(reader);
      assertSameData(reader);
      reader.call("SELECT", "3");
      assertThat(reader.call("GET", "elsewhere")).isEqualTo(Resp.bulk("2"));
      assertThat(reader.call("TTL", "elsewhere")).isNotEqualTo(Resp.integer(-1));
      assertThat(info(writer, "connected_slaves")).isEqualTo("1");
    }
  }

  @Test
  void clients_cannot_write_to_a_replica_until_it_is_promoted() throws InterruptedException {
    writer.call("SET", "k", "v");
    try (ServerFixture replica = replicaOf(primary.server().port())) {
      final MuninnClient client = replica.connect();
      awaitInSync(client);
      for (final String command :
          List.of("SET k 2", "DEL k", "FLUSHALL", "BLPOP l 0", "GETDEL k")) {
        assertThat(client.call(command.split(" "))).as(command).asString().contains("READONLY");
      }
      client.call("MULTI");
      client.call("SET", "k", "2");
      assertThat(client.call("EXEC")).asString().contains("READONLY");
      assertThat(client.call("GET", "k")).isEqualTo(Resp.bulk("v"));
      assertThat(info(client, "role")).isEqualTo("slave");

      assertThat(client.call("REPLICAOF", "NO", "ONE")).isEqualTo(Resp.OK);
      assertThat(client.call("SET", "k", "2")).isEqualTo(Resp.OK);
      assertThat(info(client, "role")).isEqualTo("master");
      writer.call("SET", "later", "1");
      assertThat(client.call("EXISTS", "later")).isEqualTo(Resp.integer(0));
    }
  }

  @Test
  void a_brief_interruption_costs_only_what_was_missed() throws Exception {
    try (CuttableProxy network = new CuttableProxy(primary.server().port());
        ServerFixture replica = replicaOf(network.port())) {
      final MuninnClient reader = replica.connect();
      final RandomCommands commands = new RandomCommands(2);
      run(commands, 100);
      awaitInSync(reader);
      for (int i = 0; i < 3; i++) {
        network.refuse(true);
        run(commands, 100);
        network.refuse(false);
        run(commands, 100);
      }
      awaitInSync(reader);
      assertSameData(reader);
      assertThat(info(writer, "sync_full")).isEqualTo("1");
      assertThat(Integer.parseInt(info(writer, "sync_partial_ok"))).isPositive();
    }
  }

  @Test
  void connections_cut_anywhere_never_make_the_copies_diverge() throws Exception {
    try (CuttableProxy network = new CuttableProxy(primary.server().port());
        ServerFixture replica = replicaOf(network.port())) {
      final MuninnClient reader = replica.connect();
      final MuninnClient observer = replica.connect();
      for (int i = 0; i < 4; i++) {
        final Thread cutter =
            Thread.ofVirtual()
                .start(
                    () -> {
                      await(() -> info(observer, "master_link_status").equals("up"));
                      network.cut();
                    });
        while (cutter.isAlive()) {
          writer.call("MULTI");
          writer.call("INCR", "a");
          writer.call("APPEND", "filler", "x".repeat(50));
          writer.call("INCR", "b");
          writer.call("EXEC");
          final Resp.ArrayReply seen = (Resp.ArrayReply) reader.call("MGET", "a", "b");
          assertThat(seen.elements().getFirst()).isEqualTo(seen.elements().getLast());
        }
      }
      awaitInSync(reader);
      assertThat(reader.call("MGET", "a", "b", "filler"))
          .isEqualTo(writer.call("MGET", "a", "b", "filler"));
    }
  }

  @Test
  void missing_more_than_the_backlog_holds_costs_a_full_copy() throws Exception {
    try (CuttableProxy network = new CuttableProxy(primary.server().port());
        ServerFixture replica = replicaOf(network.port())) {
      final MuninnClient reader = replica.connect();
      awaitInSync(reader);
      network.refuse(true);
      writer.call("SET", "large", "x".repeat(200_000));
      network.refuse(false);
      await(() -> info(writer, "sync_full").equals("2"));
      awaitInSync(reader);
      assertThat(reader.call("GET", "large")).isEqualTo(writer.call("GET", "large"));
    }
  }

  @Test
  void replicas_hide_expired_keys_but_leave_removing_them_to_the_primary() {
    final EngineHarness harness = new EngineHarness();
    harness.keyspace().setExpiryMode(ExpiryMode.HIDE);
    final EngineHarness.Client client = harness.connect();
    client.run("SET k v PX 10");
    harness.log().clear();
    harness.advanceMillis(20);
    harness.engine().tick();

    assertThat(client.run("GET k")).isEqualTo(Resp.NullReply.BULK);
    assertThat(client.run("RANDOMKEY")).isEqualTo(Resp.NullReply.BULK);
    assertThat(client.run("KEYS *")).isEqualTo(Resp.array());
    assertThat(client.run("DBSIZE")).isEqualTo(Resp.integer(1));
    assertThat(harness.log()).isEmpty();
  }

  @Test
  void expired_keys_disappear_from_replicas_too() throws InterruptedException {
    try (ServerFixture replica = replicaOf(primary.server().port())) {
      final MuninnClient reader = replica.connect();
      awaitInSync(reader);
      writer.call("SET", "k", "v", "PX", "50");
      await(() -> writer.call("DBSIZE").equals(Resp.integer(0)));
      awaitInSync(reader);
      assertThat(reader.call("DBSIZE")).isEqualTo(Resp.integer(0));
    }
  }

  @Test
  void a_replica_can_have_replicas_of_its_own() throws InterruptedException {
    writer.call("SET", "k", "1");
    try (ServerFixture middle = replicaOf(primary.server().port());
        ServerFixture last = replicaOf(middle.server().port())) {
      final MuninnClient reader = last.connect();
      await(() -> reader.call("GET", "k").equals(Resp.bulk("1")));
      writer.call("INCR", "k");
      await(() -> reader.call("GET", "k").equals(Resp.bulk("2")));
    }
  }

  @Test
  void published_messages_reach_the_subscribers_of_replicas() throws InterruptedException {
    try (ServerFixture replica = replicaOf(primary.server().port())) {
      awaitInSync(replica.connect());
      final MuninnClient subscriber = replica.connect();
      subscriber.call("SUBSCRIBE", "news");
      writer.call("PUBLISH", "news", "hello");
      assertThat(subscriber.read()).asString().contains("hello");
    }
  }

  @Test
  void a_replica_with_a_log_restarts_with_the_copied_data_only() throws InterruptedException {
    final String[] settings = {"dir", directory.toString(), "appendonly", "yes"};
    try (ServerFixture replica = ServerFixture.start(settings)) {
      final MuninnClient client = replica.connect();
      client.call("SET", "own", "1");
      writer.call("SET", "copied", "1");
      final Resp follow = client.call("REPLICAOF", "127.0.0.1", port());
      assertThat(follow).isEqualTo(Resp.OK);
      awaitInSync(client);
      writer.call("INCR", "copied");
      awaitInSync(client);
    }
    try (ServerFixture restarted = ServerFixture.start(settings)) {
      final MuninnClient client = restarted.connect();
      assertThat(client.call("KEYS", "*")).isEqualTo(Resp.array(Resp.bulk("copied")));
      assertThat(client.call("GET", "copied")).isEqualTo(Resp.bulk("2"));
    }
  }

  @Test
  void waiting_clients_are_released_when_a_server_becomes_a_replica() throws InterruptedException {
    try (ServerFixture server = ServerFixture.start()) {
      final MuninnClient waiting = server.connect();
      final MuninnClient client = server.connect();
      waiting.send("BLPOP", "l", "0");
      await(() -> info(client, "blocked_clients").equals("1"));
      client.call("REPLICAOF", "127.0.0.1", port());
      assertThat(waiting.read()).asString().contains("UNBLOCKED");
      assertThat(client.call("REPLICAOF", "127.0.0.1", port())).asString().contains("Already");
      assertThat(client.call("CONFIG", "GET", "replicaof")).asString().contains(port());
    }
  }

  @Test
  void a_password_is_needed_and_never_shown() throws InterruptedException {
    try (ServerFixture locked = ServerFixture.start("requirepass", "secret");
        ServerFixture wrong = replicaOf(locked.server().port(), "masterauth", "wrong");
        ServerFixture right = replicaOf(locked.server().port(), "masterauth", "secret")) {
      final MuninnClient client = right.connect();
      await(() -> info(client, "master_link_status").equals("up"));
      assertThat(info(wrong.connect(), "master_link_status")).isEqualTo("down");
      assertThat(client.call("CONFIG", "GET", "*").toString()).doesNotContain("secret");
      assertThat(locked.connect().call("REPLSYNC", "?", "-1")).asString().contains("NOAUTH");
    }
  }

  @Test
  void following_oneself_or_something_else_does_no_harm() throws Exception {
    writer.call("SET", "k", "v");
    writer.call("REPLICAOF", "127.0.0.1", port());
    Thread.sleep(300);
    assertThat(writer.call("GET", "k")).isEqualTo(Resp.bulk("v"));
    assertThat(info(writer, "master_link_status")).isEqualTo("down");
    assertThat(writer.call("REPLICAOF", "127.0.0.1", "0")).asString().contains("Invalid");
    writer.call("REPLICAOF", "NO", "ONE");
    assertThat(writer.call("SET", "k", "w")).isEqualTo(Resp.OK);
  }

  @Test
  void a_primary_with_more_databases_is_refused_without_keeping_half_its_data()
      throws InterruptedException {
    writer.call("SELECT", "9");
    writer.call("SET", "k", "v");
    try (ServerFixture replica = replicaOf(primary.server().port(), "databases", "2")) {
      final MuninnClient client = replica.connect();
      await(() -> !info(writer, "sync_full").equals("0"));
      Thread.sleep(100);
      assertThat(info(client, "master_link_status")).isEqualTo("down");
      assertThat(client.call("DBSIZE")).isEqualTo(Resp.integer(0));
    }
  }

  @Test
  void a_silent_replica_is_dropped() {
    try (ServerFixture impatient = ServerFixture.start("repl-timeout", "1")) {
      final MuninnClient fake = impatient.connect();
      final MuninnClient client = impatient.connect();
      fake.send("REPLSYNC", "?", "-1");
      await(() -> info(client, "connected_slaves").equals("1"));
      await(() -> info(client, "connected_slaves").equals("0"));
      assertThat(client.call("REPLACK", "1")).asString().contains("only replicas");
    }
  }

  @Test
  void temporary_files_are_cleaned_up() throws IOException, InterruptedException {
    try (ServerFixture replica = replicaOf(primary.server().port(), "dir", directory.toString())) {
      awaitInSync(replica.connect());
      try (Stream<Path> files = Files.list(directory)) {
        assertThat(files).isEmpty();
      }
    }
  }

  private ServerFixture replicaOf(final int port, final String... settings) {
    final String[] all = Arrays.copyOf(settings, settings.length + 2);
    all[settings.length] = "replicaof";
    all[settings.length + 1] = "127.0.0.1 " + port;
    return ServerFixture.start(all);
  }

  private String port() {
    return Integer.toString(primary.server().port());
  }

  private void run(final RandomCommands commands, final int count) {
    for (int i = 0; i < count; i++) {
      writer.call(commands.next());
    }
  }

  private void assertSameData(final MuninnClient reader) {
    assertThat(RandomCommands.dump(reader)).isEqualTo(RandomCommands.dump(writer));
  }

  private void awaitInSync(final MuninnClient reader) {
    awaitInSync(reader, writer);
  }

  static void awaitInSync(final MuninnClient reader, final MuninnClient writer) {
    await(
        () ->
            info(reader, "master_link_status").equals("up")
                && info(reader, "slave_repl_offset").equals(info(writer, "master_repl_offset")));
  }

  static void await(final BooleanSupplier condition) {
    final long deadline = System.nanoTime() + PATIENCE.toNanos();
    while (!condition.getAsBoolean()) {
      assertThat(System.nanoTime()).as("gave up waiting").isLessThan(deadline);
      try {
        Thread.sleep(5);
      } catch (final InterruptedException _) {
        Thread.currentThread().interrupt();
      }
    }
  }

  static String info(final MuninnClient client, final String field) {
    return ((Resp.BulkString) client.call("INFO"))
        .value()
        .toString()
        .lines()
        .filter(line -> line.startsWith(field + ":"))
        .map(line -> line.substring(field.length() + 1))
        .findFirst()
        .orElseThrow();
  }
}
