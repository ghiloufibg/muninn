package io.github.ghiloufibg.muninn.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.ghiloufibg.muninn.client.MuninnClient;
import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.core.exception.MuninnPersistenceException;
import io.github.ghiloufibg.muninn.persistence.AppendOnlyFile;
import io.github.ghiloufibg.muninn.persistence.ChunkedBuffer;
import io.github.ghiloufibg.muninn.persistence.SnapshotFile;
import io.github.ghiloufibg.muninn.protocol.ProtocolVersion;
import io.github.ghiloufibg.muninn.protocol.Resp;
import io.github.ghiloufibg.muninn.protocol.command.CommandParser;
import io.github.ghiloufibg.muninn.store.EncodingLimits;
import io.github.ghiloufibg.muninn.store.Keyspace;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AofTest {

  @TempDir private Path directory;

  @Test
  void any_sequence_of_changes_survives_a_restart_and_a_rewrite() throws InterruptedException {
    final String before;
    try (ServerFixture fixture = start()) {
      final MuninnClient client = fixture.connect();
      final RandomCommands commands = new RandomCommands(4);
      for (int i = 0; i < 6_000; i++) {
        client.call(commands.next());
      }
      before = RandomCommands.dump(client);
    }
    final long originalSize;
    try (ServerFixture fixture = start()) {
      final MuninnClient client = fixture.connect();
      assertThat(RandomCommands.dump(client)).isEqualTo(before);

      originalSize = directory.resolve("appendonly.aof").toFile().length();
      client.call("BGREWRITEAOF");
      awaitRewrite(client);
    }
    assertThat(directory.resolve("appendonly.aof").toFile().length()).isLessThan(originalSize / 2);
    try (ServerFixture fixture = start()) {
      assertThat(RandomCommands.dump(fixture.connect())).isEqualTo(before);
    }
  }

  @Test
  void changes_made_during_rewrites_are_not_lost() {
    final int writes = 30_000;
    try (ServerFixture fixture = start()) {
      final MuninnClient client = fixture.connect();
      for (int i = 0; i < writes; i++) {
        client.send("RPUSH", "list", Integer.toString(i));
        if (i % 5_000 == 0) {
          client.send("BGREWRITEAOF");
          client.read();
        }
        client.read();
      }
    }
    try (ServerFixture fixture = start()) {
      final MuninnClient client = fixture.connect();
      assertThat(client.call("LLEN", "list")).isEqualTo(Resp.integer(writes));
      assertThat(client.call("LINDEX", "list", "-1"))
          .isEqualTo(Resp.bulk(Integer.toString(writes - 1)));
    }
  }

  @Test
  void a_key_that_expired_while_logged_does_not_come_back() throws InterruptedException {
    try (ServerFixture fixture = start()) {
      final MuninnClient client = fixture.connect();
      client.call("RPUSH", "list", "a");
      client.call("PEXPIRE", "list", "300");
      client.call("RPUSH", "list", "b");
      client.call("SET", "stays", "1");
    }
    Thread.sleep(300);
    try (ServerFixture fixture = start()) {
      // Replaying the second push with the key already expired would recreate it without expiry.
      assertThat(fixture.connect().call("EXISTS", "list")).isEqualTo(Resp.integer(0));
      assertThat(fixture.connect().call("EXISTS", "stays")).isEqualTo(Resp.integer(1));
    }
  }

  @Test
  void turning_the_log_on_keeps_the_data_of_an_existing_snapshot() {
    try (ServerFixture fixture = start("appendonly", "no")) {
      fixture.connect().call("SET", "from-snapshot", "1");
      fixture.connect().call("SAVE");
    }
    try (ServerFixture fixture = start()) {
      fixture.connect().call("SET", "from-log", "1");
    }
    try (ServerFixture fixture = start()) {
      assertThat(fixture.connect().call("EXISTS", "from-snapshot", "from-log"))
          .isEqualTo(Resp.integer(2));
    }
  }

  @Test
  void a_half_written_transaction_is_not_replayed() throws IOException {
    try (ServerFixture fixture = start()) {
      final MuninnClient client = fixture.connect();
      client.call("SET", "a", "before");
      client.call("MULTI");
      client.call("SET", "a", "after");
      client.call("SET", "b", "after");
      client.call("EXEC");
    }
    final Path log = directory.resolve("appendonly.aof");
    final byte[] intact = Files.readAllBytes(log);
    Files.write(log, Arrays.copyOf(intact, intact.length - 5));

    try (ServerFixture fixture = start()) {
      final MuninnClient client = fixture.connect();
      assertThat(client.call("GET", "a")).isEqualTo(Resp.bulk("before"));
      assertThat(client.call("EXISTS", "b")).isEqualTo(Resp.integer(0));
    }
  }

  @Test
  void a_log_with_foreign_commands_refuses_to_start() throws IOException {
    for (final String content : List.of("*1\r\n$4\r\nSAVE\r\n", "*1\r\n$4\r\nWHAT\r\n")) {
      Files.writeString(directory.resolve("appendonly.aof"), content);
      assertThatThrownBy(() -> start()).isInstanceOf(MuninnPersistenceException.class);
    }
  }

  @Test
  void a_killed_server_loses_no_acknowledged_write() throws IOException, InterruptedException {
    final Process process =
        new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp",
                System.getProperty("java.class.path"),
                CrashTestServer.class.getName(),
                "port",
                "0",
                "save",
                "",
                "dir",
                directory.toString(),
                "appendonly",
                "yes",
                "appendfsync",
                "always")
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start();
    int acknowledged = 0;
    try (BufferedReader output =
            new BufferedReader(
                new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8));
        MuninnClient client =
            MuninnClient.connect(
                "127.0.0.1", Integer.parseInt(output.readLine()), Duration.ofSeconds(10))) {
      Thread.ofVirtual()
          .start(
              () -> {
                sleep(Duration.ofMillis(500));
                process.destroyForcibly();
              });
      while (client.call("SET", "key:" + acknowledged, "v").equals(Resp.OK)) {
        acknowledged++;
      }
    } catch (final RuntimeException _) {
      // The connection breaks at whatever point the process was killed.
    }
    process.waitFor();

    assertThat(acknowledged).isPositive();
    try (ServerFixture fixture = start()) {
      final int survived = (int) ((Resp.IntegerReply) fixture.connect().call("DBSIZE")).value();
      // The last write may have been logged without its reply making it out.
      assertThat(survived).isBetween(acknowledged, acknowledged + 1);
    }
  }

  @Test
  void a_failing_disk_never_acknowledges_a_write_that_must_be_durable() {
    final List<Resp> replies = new ArrayList<>();
    final CommandEngine engine = engineOnFullDisk("always");
    execute(engine, replies, "SET k v");

    assertThat(replies).isEmpty();
    assertThat(engine.hasFailed()).isTrue();
  }

  @Test
  void a_failing_disk_makes_the_server_read_only_under_relaxed_policies() {
    final List<Resp> replies = new ArrayList<>();
    final CommandEngine engine = engineOnFullDisk("everysec");
    execute(engine, replies, "SET k v");
    execute(engine, replies, "SET k v2");
    execute(engine, replies, "GET k");

    assertThat(engine.hasFailed()).isFalse();
    assertThat(replies.get(1)).asString().contains("MISCONF");
    assertThat(replies.get(2)).isEqualTo(Resp.bulk("v"));
  }

  private static CommandEngine engineOnFullDisk(final String policy) {
    final Path full = Path.of("/dev/full");
    assumeTrue(Files.exists(full), "needs /dev/full");
    final Keyspace keyspace =
        new Keyspace(1, EncodingLimits.DEFAULT, InstantSource.system(), new Random(1));
    final ServerConfig config = ServerConfig.of("appendfsync", policy);
    return new CommandEngine(
        keyspace,
        config,
        new SnapshotManager(
            keyspace,
            new SnapshotFile(Path.of("unused")),
            SavePoints.parse(""),
            Runnable::run,
            Runnable::run),
        new AofManager(
            keyspace,
            full,
            AppendOnlyFile.open(full, 0),
            config,
            new AofManager.Executors(Runnable::run, Runnable::run, Runnable::run)),
        Optional.empty(),
        new EngineHarness.NoLinks(),
        System::nanoTime);
  }

  private static void execute(
      final CommandEngine engine, final List<Resp> replies, final String command) {
    final List<Bytes> arguments = Stream.of(command.split(" ")).map(Bytes::of).toList();
    final Session session =
        new Session(
            new ReplyChannel() {
              @Override
              public void reply(final Resp reply) {
                replies.add(reply);
              }

              @Override
              public void push(final Resp message) {}

              @Override
              public void skipReply() {}

              @Override
              public void stream(final byte[] commands) {}

              @Override
              public void sendSnapshot(final ChunkedBuffer snapshot) {}

              @Override
              public void closeNow() {}

              @Override
              public void useProtocol(final ProtocolVersion version) {}

              @Override
              public void closeAfterReplies() {}
            });
    engine.connect(session);
    engine.handle(
        session, new CommandEngine.Request(new CommandParser().parse(arguments), arguments));
    engine.endBatch();
  }

  private static void awaitRewrite(final MuninnClient client) throws InterruptedException {
    while (client.call("INFO", "persistence").toString().contains("aof_rewrite_in_progress:1")) {
      Thread.sleep(5);
    }
    assertThat(client.call("INFO", "persistence").toString())
        .contains("aof_last_bgrewrite_status:ok");
  }

  private static void sleep(final Duration duration) {
    try {
      Thread.sleep(duration);
    } catch (final InterruptedException _) {
      Thread.currentThread().interrupt();
    }
  }

  private ServerFixture start(final String... overrides) {
    final List<String> settings =
        new ArrayList<>(List.of("dir", directory.toString(), "appendonly", "yes"));
    settings.addAll(List.of(overrides));
    return ServerFixture.start(settings.toArray(String[]::new));
  }
}
