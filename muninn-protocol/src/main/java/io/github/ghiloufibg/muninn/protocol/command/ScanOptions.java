package io.github.ghiloufibg.muninn.protocol.command;

import static io.github.ghiloufibg.muninn.protocol.command.Arguments.integerBetween;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.core.GlobPattern;
import io.github.ghiloufibg.muninn.core.Numbers;
import io.github.ghiloufibg.muninn.core.exception.MuninnCommandException;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/** Where an incremental iteration continues, and what it should return. */
public record ScanOptions(
    long cursor, Optional<GlobPattern> pattern, int count, Optional<String> type) {

  private static final int DEFAULT_COUNT = 10;

  /** The type filter only makes sense for whole keys, not for elements of a collection. */
  static ScanOptions parse(final List<Bytes> arguments, final boolean allowType) {
    final long cursor =
        Numbers.parseLong(arguments.getFirst())
            .orElseThrow(() -> new MuninnCommandException("invalid cursor"));
    Optional<GlobPattern> pattern = Optional.empty();
    int count = DEFAULT_COUNT;
    Optional<String> type = Optional.empty();
    for (int i = 1; i < arguments.size(); i += 2) {
      if (i + 1 == arguments.size()) {
        throw Arguments.syntaxError();
      }
      final Bytes value = arguments.get(i + 1);
      switch (Arguments.keyword(arguments.get(i))) {
        case "MATCH" -> pattern = Optional.of(GlobPattern.compile(value));
        case "COUNT" -> count = integerBetween(value, 1, Integer.MAX_VALUE, "syntax error");
        case "TYPE" -> {
          if (!allowType) {
            throw Arguments.syntaxError();
          }
          type = Optional.of(value.toString().toLowerCase(Locale.ROOT));
        }
        default -> throw Arguments.syntaxError();
      }
    }
    return new ScanOptions(cursor, pattern, count, type);
  }

  public boolean matches(final Bytes name) {
    return pattern.isEmpty() || pattern.get().matches(name);
  }
}
