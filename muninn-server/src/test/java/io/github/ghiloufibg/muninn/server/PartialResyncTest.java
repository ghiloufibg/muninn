package io.github.ghiloufibg.muninn.server;

import static io.github.ghiloufibg.muninn.server.ReplicationTest.awaitInSync;
import static io.github.ghiloufibg.muninn.server.ReplicationTest.info;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.ghiloufibg.muninn.client.MuninnClient;
import io.github.ghiloufibg.muninn.protocol.Resp;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Servers that come back or change roles copy only what they missed. */
class PartialResyncTest {

  private static final String[] LOG = {"appendonly", "yes"};
  private static final String[] SNAPSHOTS = {"save", "3600 1"};

  @TempDir private Path directory;
  private final RandomCommands commands = new RandomCommands(7);
  private ServerFixture primary;
  private MuninnClient writer;

  @BeforeEach
  void startPrimary() {
    primary = start("primary", LOG);
    writer = primary.connect();
  }

  @AfterEach
  void closePrimary() {
    primary.close();
  }

  @Test
  void a_replica_with_a_log_continues_after_a_restart() throws InterruptedException {
    restartReplica(LOG);
  }

  @Test
  void a_replica_with_snapshots_continues_after_a_restart() throws InterruptedException {
    restartReplica(SNAPSHOTS);
  }

  private void restartReplica(final String... storage) throws InterruptedException {
    write(300);
    try (ServerFixture replica = follow("replica", primary, storage)) {
      awaitInSync(replica.connect(), writer);
      write(300);
      // The next command goes to this database without saying so again.
      writer.call("SELECT", "3");
      writer.call("RPUSH", "elsewhere", "1");
      awaitInSync(replica.connect(), writer);
    }
    writer.call("RPUSH", "elsewhere", "2");
    writer.call("SELECT", "0");
    write(300);
    for (int restarts = 1; restarts <= 2; restarts++) {
      try (ServerFixture replica = follow("replica", primary, storage)) {
        final MuninnClient reader = replica.connect();
        awaitInSync(reader, writer);
        assertSameData(reader);
        write(100);
        awaitInSync(reader, writer);
        assertSameData(reader);
        reader.call("SELECT", "3");
        assertThat(reader.call("LRANGE", "elsewhere", "0", "-1"))
            .isEqualTo(Resp.array(Resp.bulk("1"), Resp.bulk("2")));
      }
      assertThat(info(writer, "sync_full")).isEqualTo("1");
      assertThat(info(writer, "sync_partial_ok")).isEqualTo(Integer.toString(restarts));
      write(100);
    }
  }

  @Test
  void a_crash_at_any_moment_never_applies_a_change_twice_or_not_at_all() throws Exception {
    writer.call("SET", "filler", "x".repeat(500));
    final List<Path> crashes = new ArrayList<>();
    try (ServerFixture replica = follow("replica", primary, LOG)) {
      final MuninnClient reader = replica.connect();
      awaitInSync(reader, writer);
      for (int i = 0; i < 12; i++) {
        for (int n = 0; n < 20; n++) {
          count();
        }
        if (i == 6) {
          reader.call("BGREWRITEAOF");
        }
        final Path copy = Files.createDirectory(directory.resolve("crash" + i));
        final byte[] log = Files.readAllBytes(directory.resolve("replica/appendonly.aof"));
        // Losing power can also cut off what was written last, at any byte.
        Files.write(copy.resolve("appendonly.aof"), Arrays.copyOf(log, log.length - i * 7));
        crashes.add(copy);
      }
    }
    count();
    for (final Path crash : crashes) {
      try (ServerFixture replica = follow(crash.getFileName().toString(), primary, LOG)) {
        final MuninnClient reader = replica.connect();
        awaitInSync(reader, writer);
        final String[] keys = {"MGET", "a", "b", "filler"};
        assertThat(reader.call(keys)).isEqualTo(writer.call(keys));
      }
    }
    assertThat(Integer.parseInt(info(writer, "sync_partial_ok"))).isPositive();
  }

  private void count() {
    writer.call("MULTI");
    writer.call("INCR", "a");
    writer.call("INCR", "b");
    writer.call("EXEC");
    writer.call("APPEND", "filler", "y");
  }

  @Test
  void a_replica_continues_when_its_primary_restarts() throws InterruptedException {
    primaryRestarts("primary", LOG);
  }

  @Test
  void a_replica_continues_when_its_primary_restarts_from_a_snapshot() throws InterruptedException {
    primary.close();
    primary = start("snapshots", SNAPSHOTS);
    writer = primary.connect();
    primaryRestarts("snapshots", SNAPSHOTS);
  }

  private void primaryRestarts(final String name, final String... storage)
      throws InterruptedException {
    write(200);
    try (ServerFixture replica = follow("replica", primary)) {
      final MuninnClient reader = replica.connect();
      awaitInSync(reader, writer);
      final String port = port(primary);
      primary.close();
      primary = start(name, with(storage, "port", port));
      writer = primary.connect();
      write(200);
      awaitInSync(reader, writer);
      assertSameData(reader);
      assertThat(info(writer, "sync_full")).isEqualTo("0");
      assertThat(info(writer, "master_replid")).isEqualTo(info(reader, "master_replid"));
    }
  }

  @Test
  void replicas_continue_with_the_one_that_takes_over() throws InterruptedException {
    write(200);
    try (ServerFixture next = follow("next", primary);
        ServerFixture other = follow("other", primary)) {
      final MuninnClient successor = next.connect();
      final MuninnClient reader = other.connect();
      awaitInSync(successor, writer);
      awaitInSync(reader, writer);
      writer.call("SELECT", "3");
      writer.call("SET", "elsewhere", "1");
      writer.call("SELECT", "0");
      awaitInSync(successor, writer);
      awaitInSync(reader, writer);
      primary.close();

      successor.call("REPLICAOF", "NO", "ONE");
      write(200, successor);
      reader.call("REPLICAOF", "127.0.0.1", port(next));
      awaitInSync(reader, successor);
      assertThat(RandomCommands.dump(reader)).isEqualTo(RandomCommands.dump(successor));

      primary = follow("primary", next, LOG);
      final MuninnClient returned = primary.connect();
      awaitInSync(returned, successor);
      assertThat(RandomCommands.dump(returned)).isEqualTo(RandomCommands.dump(successor));
      assertThat(info(successor, "sync_full")).isEqualTo("0");
      assertThat(info(successor, "sync_partial_ok")).isEqualTo("2");
    }
  }

  @Test
  void a_former_primary_with_changes_of_its_own_gives_them_up() throws InterruptedException {
    writer.call("SET", "k", "1");
    try (ServerFixture next = follow("next", primary)) {
      final MuninnClient successor = next.connect();
      awaitInSync(successor, writer);
      successor.call("REPLICAOF", "NO", "ONE");
      writer.call("INCR", "k");
      writer.call("SET", "lost", "1");
      // As long as what is lost, so that the old position looks plausible.
      successor.call("INCR", "k");
      successor.call("SET", "kept", "1");
      write(100, successor);

      writer.call("REPLICAOF", "127.0.0.1", port(next));
      awaitInSync(writer, successor);
      assertThat(RandomCommands.dump(writer)).isEqualTo(RandomCommands.dump(successor));
      assertThat(info(successor, "sync_full")).isEqualTo("1");
    }
  }

  @Test
  void a_replica_that_was_promoted_returns_cheaply_only_if_it_changed_nothing()
      throws InterruptedException {
    try (ServerFixture replica = follow("replica", primary, LOG)) {
      final MuninnClient client = replica.connect();
      awaitInSync(client, writer);
      writer.call("SELECT", "3");
      writer.call("SET", "elsewhere", "1");
      awaitInSync(client, writer);
      client.call("REPLICAOF", "NO", "ONE");
      writer.call("INCR", "elsewhere");
      client.call("REPLICAOF", "127.0.0.1", port(primary));
      awaitInSync(client, writer);
      client.call("SELECT", "3");
      assertThat(client.call("GET", "elsewhere")).isEqualTo(Resp.bulk("2"));
      assertThat(info(writer, "sync_full")).isEqualTo("1");

      client.call("REPLICAOF", "NO", "ONE");
      client.call("SET", "own", "1");
      client.call("REPLICAOF", "127.0.0.1", port(primary));
      awaitInSync(client, writer);
      assertThat(client.call("EXISTS", "own")).isEqualTo(Resp.integer(0));
      assertThat(info(writer, "sync_full")).isEqualTo("2");
    }
  }

  @Test
  void replicas_of_replicas_continue_wherever_they_reconnect() throws InterruptedException {
    write(100);
    try (ServerFixture last = follow("last", primary, LOG)) {
      final MuninnClient reader = last.connect();
      try (ServerFixture middle = follow("middle", primary, LOG)) {
        awaitInSync(middle.connect(), writer);
        awaitInSync(reader, writer);
        writer.call("SELECT", "3");
        writer.call("SET", "elsewhere", "1");
        reader.call("REPLICAOF", "127.0.0.1", port(middle));
        writer.call("INCR", "elsewhere");
        awaitInSync(reader, writer);
        assertThat(info(middle.connect(), "sync_full")).isEqualTo("0");

        // A full copy from a replica has to say which database the stream is at.
        try (ServerFixture fresh = follow("fresh", middle)) {
          final MuninnClient observer = fresh.connect();
          awaitInSync(observer, writer);
          writer.call("INCR", "elsewhere");
          awaitInSync(observer, writer);
          observer.call("SELECT", "3");
          assertThat(observer.call("GET", "elsewhere")).isEqualTo(Resp.bulk("3"));
        }
      }
      reader.call("REPLICAOF", "127.0.0.1", port(primary));
      writer.call("INCR", "elsewhere");
      writer.call("SELECT", "0");
      awaitInSync(reader, writer);
      assertSameData(reader);
      reader.call("SELECT", "3");
      assertThat(reader.call("GET", "elsewhere")).isEqualTo(Resp.bulk("4"));
      assertThat(info(writer, "sync_full")).isEqualTo("2");
    }
  }

  @Test
  void keys_whose_expiry_changed_during_the_absence_survive_it() throws InterruptedException {
    for (final String[] storage : List.of(LOG, SNAPSHOTS)) {
      try (ServerFixture replica = follow(storage[0], primary, storage)) {
        writer.call("SET", "k", "v", "PX", "400");
        awaitInSync(replica.connect(), writer);
      }
      writer.call("PERSIST", "k");
      Thread.sleep(450);
      try (ServerFixture replica = follow(storage[0], primary, storage)) {
        final MuninnClient reader = replica.connect();
        awaitInSync(reader, writer);
        assertThat(reader.call("GET", "k")).isEqualTo(Resp.bulk("v"));
      }
    }
    assertThat(info(writer, "sync_full")).isEqualTo("2");
    assertThat(info(writer, "sync_partial_ok")).isEqualTo("2");
  }

  @Test
  void refusals_keep_the_position_but_nonsense_leads_to_a_full_copy() throws Exception {
    writer.call("SET", "k", "v");
    try (ServerFixture replica = follow("replica", primary, LOG)) {
      awaitInSync(replica.connect(), writer);
    }
    try (ServerSocket fake = new ServerSocket(0, 5, InetAddress.getLoopbackAddress());
        ServerFixture replica =
            start("replica", with(LOG, "replicaof", "127.0.0.1 " + fake.getLocalPort()))) {
      final List<String> first = request(fake, "-NOMASTERLINK not yet\r\n");
      assertThat(first.get(2)).isEqualTo(info(writer, "master_replid"));
      final String nonsense = "*1\r\n$3\r\nHUH\r\n";
      assertThat(request(fake, "+CONTINUE other\r\n" + nonsense)).isEqualTo(first);
      assertThat(request(fake, "")).contains("?", "-1");
      assertThat(replica.connect().call("GET", "k")).isEqualTo(Resp.bulk("v"));
    }
  }

  /** Answers the next connection and returns the lines of its request that carry content. */
  private static List<String> request(final ServerSocket fake, final String answer)
      throws IOException {
    try (Socket socket = fake.accept()) {
      final BufferedReader input =
          new BufferedReader(
              new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
      final List<String> lines = new ArrayList<>();
      while (lines.size() < 7) {
        lines.add(input.readLine());
      }
      socket.getOutputStream().write(answer.getBytes(StandardCharsets.US_ASCII));
      socket.shutdownOutput();
      while (input.readLine() != null) {
        // Closing at once could discard the answer.
      }
      return lines.subList(2, 7);
    }
  }

  private ServerFixture start(final String name, final String... settings) {
    try {
      final Path data = Files.createDirectories(directory.resolve(name));
      return ServerFixture.start(with(settings, "dir", data.toString()));
    } catch (final IOException failure) {
      throw new AssertionError(failure);
    }
  }

  private ServerFixture follow(
      final String name, final ServerFixture source, final String... settings) {
    return start(name, with(settings, "replicaof", "127.0.0.1 " + port(source)));
  }

  private static String[] with(final String[] settings, final String name, final String value) {
    return Stream.concat(Stream.of(settings), Stream.of(name, value)).toArray(String[]::new);
  }

  private static String port(final ServerFixture server) {
    return Integer.toString(server.server().port());
  }

  private void write(final int count) {
    write(count, writer);
  }

  private void write(final int count, final MuninnClient client) {
    for (int i = 0; i < count; i++) {
      client.call(commands.next());
    }
  }

  private void assertSameData(final MuninnClient reader) {
    assertThat(RandomCommands.dump(reader)).isEqualTo(RandomCommands.dump(writer));
  }
}
