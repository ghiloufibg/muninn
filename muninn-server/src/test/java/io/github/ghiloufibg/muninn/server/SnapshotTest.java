package io.github.ghiloufibg.muninn.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.ghiloufibg.muninn.client.MuninnClient;
import io.github.ghiloufibg.muninn.core.exception.MuninnCommandException;
import io.github.ghiloufibg.muninn.core.exception.MuninnPersistenceException;
import io.github.ghiloufibg.muninn.protocol.Resp;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SnapshotTest {

  @TempDir private Path directory;

  @Test
  void saved_data_is_back_after_a_restart() {
    try (ServerFixture fixture = start("save", "")) {
      final MuninnClient client = fixture.connect();
      client.call("SET", "saved", "1");
      assertThat(client.call("SAVE")).isEqualTo(Resp.OK);
      client.call("SET", "unsaved", "1");
    }
    try (ServerFixture fixture = start("save", "")) {
      final MuninnClient client = fixture.connect();
      assertThat(client.call("GET", "saved")).isEqualTo(Resp.bulk("1"));
      assertThat(client.call("GET", "unsaved")).isEqualTo(Resp.NullReply.BULK);
    }
  }

  @Test
  void background_save_completes_while_clients_are_served() throws InterruptedException {
    try (ServerFixture fixture = start("save", "")) {
      final MuninnClient client = fixture.connect();
      for (int i = 0; i < 1_000; i++) {
        client.call("SET", "key:" + i, "x".repeat(1_000));
      }
      assertThat(client.call("BGSAVE"))
          .isEqualTo(new Resp.SimpleString("Background saving started"));
      while (client.call("INFO", "persistence").toString().contains("bgsave_in_progress:1")) {
        Thread.sleep(5);
      }
      assertThat(client.call("INFO", "persistence").toString())
          .contains("changes_since_last_save:0", "last_bgsave_status:ok");
      assertThat(directory.resolve("dump.muninn")).exists();
    }
  }

  @Test
  void shutdown_saves_only_when_save_points_are_configured() {
    try (ServerFixture fixture = start("save", "3600 1")) {
      fixture.connect().call("SET", "k", "v");
      fixture.connect().call("BGSAVE");
      fixture.connect().call("SET", "k2", "v");
    }
    try (ServerFixture fixture = start("save", "")) {
      assertThat(fixture.connect().call("EXISTS", "k", "k2")).isEqualTo(Resp.integer(2));
      fixture.connect().call("DEL", "k");
    }
    try (ServerFixture fixture = start("save", "")) {
      assertThat(fixture.connect().call("EXISTS", "k")).isEqualTo(Resp.integer(1));
    }
  }

  @Test
  void a_corrupt_snapshot_refuses_to_start() throws IOException {
    Files.writeString(directory.resolve("dump.muninn"), "this is not a snapshot");

    assertThatThrownBy(() -> start("save", ""))
        .isInstanceOf(MuninnPersistenceException.class)
        .hasMessageContaining("corrupt");
  }

  @Test
  void save_points_need_both_the_time_and_the_changes() {
    final SavePoints points = SavePoints.parse("100 1 10 50");

    assertThat(points.isDue(100, 1)).isTrue();
    assertThat(points.isDue(99, 49)).isFalse();
    assertThat(points.isDue(10, 50)).isTrue();
    assertThat(SavePoints.parse("").isEnabled()).isFalse();
    for (final String invalid : new String[] {"1", "a b", "0 1"}) {
      assertThatThrownBy(() -> SavePoints.parse(invalid))
          .isInstanceOf(MuninnCommandException.class);
    }
  }

  private ServerFixture start(final String... settings) {
    final String[] all = new String[settings.length + 2];
    all[0] = "dir";
    all[1] = directory.toString();
    System.arraycopy(settings, 0, all, 2, settings.length);
    return ServerFixture.start(all);
  }
}
