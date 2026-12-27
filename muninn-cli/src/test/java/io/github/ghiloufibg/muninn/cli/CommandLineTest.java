package io.github.ghiloufibg.muninn.cli;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.core.exception.MuninnCommandException;
import java.util.List;
import org.junit.jupiter.api.Test;

class CommandLineTest {

  @Test
  void words_are_split_on_any_amount_of_space() {
    assertThat(CommandLine.split("  SET  k\tv ")).isEqualTo(bytes("SET", "k", "v"));
    assertThat(CommandLine.split("   ")).isEmpty();
  }

  @Test
  void quotes_keep_spaces_and_allow_empty_arguments() {
    assertThat(CommandLine.split("SET 'a b' \"\"")).isEqualTo(bytes("SET", "a b", ""));
    assertThat(CommandLine.split("'it\\'s \\n' é")).isEqualTo(bytes("it's \\n", "é"));
  }

  @Test
  void double_quotes_support_escapes() {
    assertThat(CommandLine.split("\"a\\n\\t\\\"\\\\\"")).isEqualTo(bytes("a\n\t\"\\"));
    assertThat(CommandLine.split("\"\\xff\\x00\""))
        .containsExactly(Bytes.wrap(new byte[] {(byte) 0xff, 0}));
  }

  @Test
  void malformed_lines_are_refused() {
    for (final String line : List.of("\"open", "'open", "\"a\"b", "\"\\x1\"", "\"\\xzz\"")) {
      assertThatThrownBy(() -> CommandLine.split(line))
          .as(line)
          .isInstanceOf(MuninnCommandException.class);
    }
  }

  private static List<Bytes> bytes(final String... texts) {
    return List.of(texts).stream().map(Bytes::of).toList();
  }
}
