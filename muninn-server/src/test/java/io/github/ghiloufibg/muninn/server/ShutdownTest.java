package io.github.ghiloufibg.muninn.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.ghiloufibg.muninn.client.MuninnClient;
import io.github.ghiloufibg.muninn.core.exception.MuninnProtocolException;
import io.github.ghiloufibg.muninn.protocol.Resp;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ShutdownTest {

  @TempDir private Path directory;

  @Test
  void replies_already_earned_are_delivered_before_closing() {
    final int requests = 1_000;
    final ServerFixture fixture = ServerFixture.start();
    final MuninnClient client = fixture.connect();
    client.call("SET", "big", "x".repeat(10_000));
    for (int i = 0; i < requests; i++) {
      client.send("GET", "big");
    }
    final MuninnClient observer = fixture.connect();
    ReplicationTest.await(
        () ->
            Long.parseLong(ReplicationTest.info(observer, "total_commands_processed")) > requests);
    final CompletableFuture<Void> closing = CompletableFuture.runAsync(fixture.server()::close);
    int received = 0;
    try {
      while (client.read() instanceof Resp.BulkString) {
        received++;
      }
    } catch (final MuninnProtocolException _) {
      // The server closed the connection after its last reply.
    }
    closing.join();

    assertThat(received).isEqualTo(requests);
  }

  @Test
  void the_command_stops_the_server_and_closes_every_client() {
    final ServerFixture fixture = ServerFixture.start();
    final MuninnClient idle = fixture.connect();
    idle.call("PING");
    final MuninnClient client = fixture.connect();
    client.send("SHUTDOWN");

    assertThat(fixture.server().awaitStop()).isTrue();
    assertThatThrownBy(client::read).isInstanceOf(MuninnProtocolException.class);
    assertThatThrownBy(idle::read).isInstanceOf(MuninnProtocolException.class);
    fixture.close();
  }

  @Test
  void the_save_mode_decides_whether_a_snapshot_is_written() {
    final Path snapshot = directory.resolve("dump.muninn");
    shutDown("SHUTDOWN");
    assertThat(snapshot).doesNotExist();
    shutDown("SHUTDOWN", "NOSAVE");
    assertThat(snapshot).doesNotExist();
    shutDown("SHUTDOWN", "SAVE");
    assertThat(snapshot).exists();
  }

  @Test
  void a_shutdown_that_cannot_save_is_called_off() throws IOException {
    try (ServerFixture fixture =
        ServerFixture.start("dir", directory.toString(), "dbfilename", "blocked")) {
      final MuninnClient client = fixture.connect();
      // A directory in place of the file makes the final rename fail.
      Files.createDirectories(directory.resolve("blocked").resolve("child"));
      assertThat(client.call("SHUTDOWN", "SAVE")).isInstanceOf(Resp.ErrorReply.class);
      assertThat(client.call("PING")).isEqualTo(new Resp.SimpleString("PONG"));
    }
  }

  @Test
  void a_client_that_never_reads_cannot_hold_up_the_shutdown() {
    final ServerFixture fixture = ServerFixture.start();
    final MuninnClient stuck = fixture.connect();
    stuck.call("SET", "big", "x".repeat(1_000_000));
    for (int i = 0; i < 100; i++) {
      stuck.send("GET", "big");
    }
    final long start = System.nanoTime();
    fixture.server().close();

    assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(5));
    fixture.close();
  }

  @Test
  void clients_beyond_the_limit_are_turned_away() {
    try (ServerFixture fixture = ServerFixture.start("maxclients", "1")) {
      fixture.connect().call("PING");
      assertThat(fixture.connect().read())
          .isEqualTo(new Resp.ErrorReply("ERR max number of clients reached"));
    }
  }

  private void shutDown(final String... command) {
    try (ServerFixture fixture = ServerFixture.start("dir", directory.toString())) {
      final MuninnClient client = fixture.connect();
      client.call("SET", "k", "v");
      client.send(command);
      fixture.server().awaitStop();
    }
  }
}
