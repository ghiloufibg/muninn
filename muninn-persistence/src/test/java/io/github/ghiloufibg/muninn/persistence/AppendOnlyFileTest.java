package io.github.ghiloufibg.muninn.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.core.exception.MuninnPersistenceException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AppendOnlyFileTest {

  @TempDir private Path directory;
  private Path path;

  @BeforeEach
  void choosePath() {
    path = directory.resolve("test.aof");
  }

  @Test
  void commands_replay_in_order_with_their_database() {
    try (AppendOnlyFile file = AppendOnlyFile.create(path, new ChunkedBuffer())) {
      file.append(0, command("SET a 1"));
      file.append(0, command("SET b 2"));
      file.append(3, command("DEL a"));
      file.append(0, command("DEL b"));
    }

    assertThat(replay())
        .containsExactly(
            "SELECT 0", "SET a 1", "SET b 2", "SELECT 3", "DEL a", "SELECT 0", "DEL b");
  }

  @Test
  void a_log_cut_short_anywhere_in_its_last_command_loses_only_that_command() throws IOException {
    try (AppendOnlyFile file = AppendOnlyFile.create(path, new ChunkedBuffer())) {
      file.append(0, command("SET a 1"));
      file.append(0, command("SET b 2"));
    }
    final byte[] intact = Files.readAllBytes(path);
    final int lastCommand = "*3\r\n$3\r\nSET\r\n$1\r\nb\r\n$1\r\n2\r\n".length();
    for (int cut = 1; cut <= lastCommand; cut++) {
      Files.write(path, Arrays.copyOf(intact, intact.length - cut));
      final List<String> commands = new ArrayList<>();
      final long validLength =
          AofReplayer.replay(path, group -> group.forEach(command -> commands.add(text(command))))
              .validLength();

      assertThat(commands).containsExactly("SELECT 0", "SET a 1");
      assertThat(validLength).isEqualTo(intact.length - lastCommand);
    }
  }

  @Test
  void appending_resumes_after_the_last_complete_command() throws IOException {
    Files.writeString(path, "*2\r\n$3\r\nDEL\r\n$1\r\na\r\n*2\r\n$3\r\nDE");
    try (AppendOnlyFile file =
        AppendOnlyFile.open(path, AofReplayer.replay(path, c -> {}).validLength())) {
      file.append(1, command("DEL b"));
    }

    assertThat(replay()).containsExactly("DEL a", "SELECT 1", "DEL b");
  }

  @Test
  void a_transaction_replays_entirely_or_not_at_all() throws IOException {
    final String complete = "*1\r\n$5\r\nMULTI\r\n*2\r\n$3\r\nDEL\r\n$1\r\na\r\n";
    Files.writeString(path, complete + "*1\r\n$4\r\nEXEC\r\n");
    assertThat(replay()).containsExactly("DEL a");

    Files.writeString(path, "*2\r\n$3\r\nDEL\r\n$1\r\nz\r\n" + complete);
    final List<String> commands = new ArrayList<>();
    final long validLength =
        AofReplayer.replay(path, group -> group.forEach(command -> commands.add(text(command))))
            .validLength();
    assertThat(commands).containsExactly("DEL z");
    assertThat(validLength).isEqualTo(Files.size(path) - complete.length());
  }

  @Test
  void damage_before_the_end_is_an_error() throws IOException {
    Files.writeString(path, "*2\r\n$3\r\nDELxx$1\r\na\r\n*2\r\n$3\r\nDEL\r\n$1\r\nb\r\n");

    assertThatThrownBy(this::replay)
        .isInstanceOf(MuninnPersistenceException.class)
        .hasMessageContaining("corrupt");
  }

  @Test
  void a_rewrite_keeps_the_commands_logged_while_it_ran() {
    try (AppendOnlyFile file = AppendOnlyFile.create(path, new ChunkedBuffer())) {
      file.append(0, command("SET old 1"));
      file.beginRewrite();
      final ChunkedBuffer compacted = new ChunkedBuffer();
      final byte[] base = "*2\r\n$3\r\nDEL\r\n$4\r\nbase\r\n".getBytes(StandardCharsets.UTF_8);
      compacted.write(base, 0, base.length);
      AppendOnlyFile.writeRewrite(path, compacted);
      file.append(0, command("SET during 1"));
      file.flush();
      file.append(2, command("SET unflushed 1"));
      file.completeRewrite();
      assertThat(file.unsyncedBytes()).isZero();
      file.append(2, command("SET after 1"));
    }

    assertThat(replay())
        .containsExactly(
            "DEL base", "SELECT 0", "SET during 1", "SELECT 2", "SET unflushed 1", "SET after 1");
  }

  @Test
  void commands_after_an_idle_rewrite_select_their_database_again() {
    try (AppendOnlyFile file = AppendOnlyFile.create(path, new ChunkedBuffer())) {
      file.append(1, command("SET a 1"));
      file.flush();
      file.beginRewrite();
      AppendOnlyFile.writeRewrite(path, new ChunkedBuffer());
      file.completeRewrite();
      file.append(1, command("SET b 1"));
    }

    assertThat(replay()).containsExactly("SELECT 1", "SET b 1");
  }

  @Test
  void an_abandoned_rewrite_changes_nothing() throws IOException {
    try (AppendOnlyFile file = AppendOnlyFile.create(path, new ChunkedBuffer())) {
      file.append(0, command("SET a 1"));
      file.beginRewrite();
      AppendOnlyFile.writeRewrite(path, new ChunkedBuffer());
      file.abandonRewrite();
    }

    assertThat(replay()).containsExactly("SELECT 0", "SET a 1");
    try (Stream<Path> files = Files.list(directory)) {
      assertThat(files).containsExactly(path);
    }
  }

  @Test
  void a_full_disk_is_reported() {
    final Path full = Path.of("/dev/full");
    assumeTrue(Files.exists(full), "needs /dev/full");
    final AppendOnlyFile file = AppendOnlyFile.open(full, 0);
    file.append(0, command("SET a 1"));

    assertThatThrownBy(file::flush).isInstanceOf(MuninnPersistenceException.class);
    assertThatThrownBy(file::flush).isInstanceOf(MuninnPersistenceException.class);
  }

  @Test
  void a_replication_position_holds_until_something_else_follows() throws IOException {
    final ReplicationPosition first = new ReplicationPosition(Bytes.of("history"), 10, 0);
    final ReplicationPosition moved = new ReplicationPosition(Bytes.of("history"), 20, 0);
    final ReplicationPosition elsewhere = new ReplicationPosition(Bytes.of("history"), 30, 3);
    try (AppendOnlyFile file = AppendOnlyFile.create(path, new ChunkedBuffer())) {
      for (final ReplicationPosition position : List.of(first, moved, elsewhere)) {
        file.append(0, command("SET a " + position.offset()));
        file.append(position);
      }
      file.flush();
      assertThat(position()).contains(elsewhere);

      file.append(first);
      file.beginRewrite();
      AppendOnlyFile.writeRewrite(path, new ChunkedBuffer());
      file.append(moved);
      file.completeRewrite();
      assertThat(position()).contains(moved);
      file.append(elsewhere);
      file.append(0, command("SET a 1"));
      file.flush();
      assertThat(position()).isEmpty();
    }
  }

  @Test
  void a_log_cut_off_anywhere_has_the_position_of_what_is_left() throws IOException {
    try (AppendOnlyFile file = AppendOnlyFile.create(path, new ChunkedBuffer())) {
      for (int i = 1; i <= 3; i++) {
        file.append(0, command("INCR a"));
        file.append(new ReplicationPosition(Bytes.of("history"), i, 0));
      }
    }
    final byte[] intact = Files.readAllBytes(path);
    for (int length = 0; length <= intact.length; length++) {
      Files.write(path, Arrays.copyOf(intact, length));
      final List<String> commands = new ArrayList<>();
      final Optional<ReplicationPosition> position =
          AofReplayer.replay(path, group -> group.forEach(each -> commands.add(text(each))))
              .position();
      commands.remove("SELECT 0");
      position.ifPresent(reached -> assertThat(commands).hasSize((int) reached.offset()));
    }
  }

  @Test
  void a_damaged_position_is_reported() throws IOException {
    for (final String damaged : List.of("REPLPOS 5", "REPLPOS", "REPLPOS x h 0", "REPLPOS 5 h")) {
      Files.writeString(path, encoded(damaged));
      assertThatThrownBy(this::position)
          .isInstanceOf(MuninnPersistenceException.class)
          .hasMessageContaining("position");
    }
  }

  private static String encoded(final String command) {
    final String[] words = command.split(" ");
    return "*"
        + words.length
        + "\r\n"
        + Stream.of(words)
            .map(word -> "$" + word.length() + "\r\n" + word + "\r\n")
            .collect(Collectors.joining());
  }

  private Optional<ReplicationPosition> position() {
    return AofReplayer.replay(path, group -> {}).position();
  }

  private List<String> replay() {
    final List<String> commands = new ArrayList<>();
    AofReplayer.replay(path, group -> group.forEach(command -> commands.add(text(command))));
    return commands;
  }

  private static List<Bytes> command(final String text) {
    return Stream.of(text.split(" ")).map(Bytes::of).toList();
  }

  private static String text(final List<Bytes> command) {
    return command.stream().map(Bytes::toString).collect(Collectors.joining(" "));
  }
}
