package io.github.ghiloufibg.muninn.cli;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.core.exception.MuninnCommandException;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Splits a line into arguments. Double quotes allow escapes such as {@code \n} and {@code \xff},
 * while single quotes only allow {@code \'}.
 */
final class CommandLine {

  private static final char NO_QUOTE = 0;
  private static final int HEX = 16;

  private final String line;
  private final List<Bytes> arguments = new ArrayList<>();
  private int position;

  private CommandLine(final String line) {
    this.line = line;
  }

  static List<Bytes> split(final String line) {
    return new CommandLine(line).split();
  }

  private List<Bytes> split() {
    skipSpaces();
    while (position < line.length()) {
      arguments.add(readArgument());
      skipSpaces();
    }
    return arguments;
  }

  private Bytes readArgument() {
    final char first = line.charAt(position);
    final char quote = first == '"' || first == '\'' ? first : NO_QUOTE;
    if (quote == NO_QUOTE) {
      final int start = position;
      while (position < line.length() && !Character.isWhitespace(line.charAt(position))) {
        position++;
      }
      return Bytes.of(line.substring(start, position));
    }
    position++;
    final Bytes argument = readQuoted(quote);
    if (position < line.length() && !Character.isWhitespace(line.charAt(position))) {
      throw invalid();
    }
    return argument;
  }

  private Bytes readQuoted(final char quote) {
    final ByteArrayOutputStream content = new ByteArrayOutputStream();
    while (position < line.length()) {
      final int current = line.codePointAt(position);
      position += Character.charCount(current);
      if (current == quote) {
        return Bytes.wrap(content.toByteArray());
      }
      if (current == '\\' && position < line.length()) {
        readEscape(quote, content);
      } else {
        content.writeBytes(Character.toString(current).getBytes(StandardCharsets.UTF_8));
      }
    }
    throw invalid();
  }

  private void readEscape(final char quote, final ByteArrayOutputStream content) {
    if (quote == '\'') {
      if (line.charAt(position) == '\'') {
        position++;
        content.write('\'');
      } else {
        content.write('\\');
      }
      return;
    }
    final int escaped = line.codePointAt(position);
    position += Character.charCount(escaped);
    switch (escaped) {
      case 'n' -> content.write('\n');
      case 'r' -> content.write('\r');
      case 't' -> content.write('\t');
      case 'x' -> content.write(readHexByte());
      default -> content.writeBytes(Character.toString(escaped).getBytes(StandardCharsets.UTF_8));
    }
  }

  private int readHexByte() {
    final int high = position < line.length() ? hexDigit(position) : -1;
    final int low = position + 1 < line.length() ? hexDigit(position + 1) : -1;
    if (high < 0 || low < 0) {
      throw invalid();
    }
    position += 2;
    return high * HEX + low;
  }

  private int hexDigit(final int index) {
    return Character.digit(line.charAt(index), HEX);
  }

  private void skipSpaces() {
    while (position < line.length() && Character.isWhitespace(line.charAt(position))) {
      position++;
    }
  }

  private static MuninnCommandException invalid() {
    return new MuninnCommandException("unbalanced quotes or invalid escape");
  }
}
