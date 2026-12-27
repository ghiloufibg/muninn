package io.github.ghiloufibg.muninn.cli;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.ghiloufibg.muninn.core.exception.MuninnCommandException;
import io.github.ghiloufibg.muninn.protocol.Resp;
import io.github.ghiloufibg.muninn.server.MuninnServer;
import io.github.ghiloufibg.muninn.server.ServerConfig;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MuninnTest {

  private final ByteArrayOutputStream output = new ByteArrayOutputStream();
  private final PrintStream out = new PrintStream(output, true, StandardCharsets.UTF_8);

  @Test
  void replies_are_formatted_for_reading() {
    final Resp nested =
        Resp.array(
            Resp.integer(1),
            Resp.array(Resp.bulk("a\n\"b\""), Resp.NullReply.BULK),
            Resp.array(),
            Resp.error("ERR", "bad"));

    assertThat(ReplyFormatter.format(nested))
        .isEqualTo(
            """
            1) (integer) 1
            2) 1) "a\\n\\"b\\""
               2) (nil)
            3) (empty array)
            4) (error) ERR bad""");
  }

  @Test
  void the_client_runs_single_commands_and_scripts() {
    try (MuninnServer server = MuninnServer.start(ServerConfig.of("port", "0", "save", ""))) {
      final String port = Integer.toString(server.port());
      assertThat(cli("", "-p", port, "SET", "greeting", "hello world")).isZero();
      assertThat(cli("", "-p", port, "INCR", "greeting")).isEqualTo(1);
      assertThat(cli("GET greeting\n\nGET \"open\nBLPOP none 0.01\nquit\nPING\n", "-p", port))
          .isZero();
    }

    assertThat(output.toString(StandardCharsets.UTF_8).lines())
        .containsExactly(
            "OK",
            "(error) ERR value is not an integer or out of range",
            "\"hello world\"",
            "unbalanced quotes or invalid escape",
            "(nil)");
  }

  @Test
  void the_client_logs_in_with_the_given_password() {
    try (MuninnServer server =
        MuninnServer.start(ServerConfig.of("port", "0", "save", "", "requirepass", "secret"))) {
      final String port = Integer.toString(server.port());
      assertThat(cli("", "-p", port, "-a", "secret", "DBSIZE")).isZero();
      assertThatThrownBy(() -> cli("", "-p", port, "-a", "wrong", "DBSIZE"))
          .hasMessageContaining("WRONGPASS");
    }
    assertThat(output.toString(StandardCharsets.UTF_8).lines()).containsExactly("(integer) 0");
  }

  @Test
  void bad_connection_options_are_refused() {
    for (final List<String> options :
        List.of(List.of("-p"), List.of("-p", "x"), List.of("--nope", "1"))) {
      assertThatThrownBy(() -> ConnectionOptions.parse(options))
          .isInstanceOf(MuninnCommandException.class);
    }
  }

  @Test
  void command_line_settings_override_the_file(@TempDir final Path directory) throws IOException {
    final Path file = directory.resolve("muninn.conf");
    Files.writeString(file, "# comment\n\nport 7000\nsave 900 1\ndbfilename \"my dump\"\n");

    assertThat(ServerLauncher.settings(List.of(file.toString(), "--port", "7001")))
        .isEqualTo(Map.of("port", "7001", "save", "900 1", "dbfilename", "my dump"));
  }

  @Test
  void bad_settings_are_refused() {
    assertThatThrownBy(() -> ServerLauncher.settings(List.of("--port")))
        .isInstanceOf(MuninnCommandException.class);
    assertThatThrownBy(() -> ServerLauncher.settings(List.of("--port", "1", "stray")))
        .isInstanceOf(MuninnCommandException.class);
    assertThatThrownBy(() -> ServerLauncher.settings(List.of("missing.conf")))
        .hasMessageContaining("no such file");
  }

  @Test
  void failures_are_reported_in_one_line() {
    assertThat(Muninn.run(List.of(), out, out)).isEqualTo(2);
    assertThat(output.toString(StandardCharsets.UTF_8)).startsWith("Usage:");
    output.reset();

    assertThat(Muninn.run(List.of("server", "--nope", "1"), out, out)).isEqualTo(1);
    assertThat(output.toString(StandardCharsets.UTF_8).lines())
        .containsExactly("muninn: unknown setting 'nope'");
    output.reset();

    assertThat(Muninn.run(List.of("cli", "-p", "1", "PING"), out, out)).isEqualTo(1);
    assertThat(output.toString(StandardCharsets.UTF_8).lines())
        .singleElement()
        .asString()
        .startsWith("muninn: ");
  }

  private int cli(final String input, final String... arguments) {
    return Repl.run(
        new ArrayList<>(List.of(arguments)),
        new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)),
        out);
  }
}
