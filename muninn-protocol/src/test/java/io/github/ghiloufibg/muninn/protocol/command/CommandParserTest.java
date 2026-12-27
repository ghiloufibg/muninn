package io.github.ghiloufibg.muninn.protocol.command;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.core.exception.MuninnCommandException;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

class CommandParserTest {

  private final CommandParser parser = new CommandParser();

  @Test
  void command_names_ignore_case() {
    assertThat(parse("gEt", "k")).isEqualTo(new StringCommand.Get(Bytes.of("k")));
  }

  @Test
  void unknown_commands_are_rejected() {
    assertRejected("unknown command 'NOPE'", "NOPE", "x");
  }

  @Test
  void argument_counts_are_checked_both_ways() {
    assertRejected("wrong number of arguments for 'get' command", "GET");
    assertRejected("wrong number of arguments for 'get' command", "GET", "a", "b");
    assertRejected("wrong number of arguments for 'del' command", "DEL");
  }

  private void assertRejected(final String message, final String... request) {
    assertThatThrownBy(() -> parse(request))
        .isInstanceOf(MuninnCommandException.class)
        .hasMessage(message);
  }

  private Command parse(final String... request) {
    return parser.parse(Stream.of(request).map(Bytes::of).toList());
  }
}
