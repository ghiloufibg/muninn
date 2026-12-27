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

  @Test
  void invalid_numbers_are_rejected_while_parsing() {
    assertRejected("value is not an integer or out of range", "INCRBY", "k", "1.5");
    assertRejected("value is not a valid float", "ZADD", "k", "abc", "m");
    assertRejected("value is not a valid float", "INCRBYFLOAT", "k", "1e-999999999");
    assertRejected("min or max is not a float", "ZCOUNT", "k", "(x", "1");
    assertRejected("decrement would overflow", "DECRBY", "k", "-9223372036854775808");
    assertRejected("value is out of range, must be positive", "LPOP", "k", "-1");
  }

  @Test
  void invalid_option_combinations_are_rejected() {
    assertRejected("syntax error", "SET", "k", "v", "NX", "XX");
    assertRejected("syntax error", "SET", "k", "v", "WHAT");
    assertRejected("syntax error", "ZADD", "k", "NX", "1");
    assertRejected(
        "XX and NX options at the same time are not compatible", "ZADD", "k", "NX", "XX", "1", "a");
    assertRejected("syntax error", "LINSERT", "k", "BESIDE", "a", "b");
    assertRejected("wrong number of arguments for 'mset' command", "MSET", "a", "1", "b");
    assertRejected("wrong number of arguments for 'hset' command", "HSET", "h", "f", "1", "g");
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
