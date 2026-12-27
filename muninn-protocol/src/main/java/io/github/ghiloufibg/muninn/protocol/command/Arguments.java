package io.github.ghiloufibg.muninn.protocol.command;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.core.Numbers;
import io.github.ghiloufibg.muninn.core.exception.MuninnCommandException;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.OptionalInt;

/** Conversions from raw arguments, with the error messages Redis clients expect. */
public final class Arguments {

  public static final String NOT_AN_INTEGER = "value is not an integer or out of range";
  public static final String NOT_A_FLOAT = "value is not a valid float";

  // Doubles span roughly 1e-324 to 1e308. Larger scales would only serve to exhaust memory.
  private static final int MAX_DECIMAL_SCALE = 400;

  // About 30 years, which keeps deadlines in nanoseconds far from overflowing.
  private static final double MAX_TIMEOUT_SECONDS = 1e9;

  private Arguments() {}

  static long integer(final Bytes argument) {
    return Numbers.parseLong(argument)
        .orElseThrow(() -> new MuninnCommandException(NOT_AN_INTEGER));
  }

  static int integerBetween(
      final Bytes argument, final int minimum, final int maximum, final String message) {
    final long value = integer(argument);
    if (value < minimum || value > maximum) {
      throw new MuninnCommandException(message);
    }
    return (int) value;
  }

  static double score(final Bytes argument) {
    return Numbers.parseDouble(argument).orElseThrow(() -> new MuninnCommandException(NOT_A_FLOAT));
  }

  public static BigDecimal decimal(final Bytes argument) {
    if (Numbers.parseDouble(argument).stream().noneMatch(Double::isFinite)) {
      throw new MuninnCommandException(NOT_A_FLOAT);
    }
    final BigDecimal value = new BigDecimal(argument.toString());
    if (Math.abs((long) value.scale()) > MAX_DECIMAL_SCALE) {
      throw new MuninnCommandException(NOT_A_FLOAT);
    }
    return value;
  }

  /** Reads an optional trailing count, as in {@code LPOP key [count]}. */
  static OptionalInt optionalCount(final List<Bytes> arguments, final int index) {
    return arguments.size() <= index
        ? OptionalInt.empty()
        : OptionalInt.of(
            integerBetween(
                arguments.get(index),
                0,
                Integer.MAX_VALUE,
                "value is out of range, must be positive"));
  }

  /** Reads a timeout in seconds, where zero means to wait forever. */
  static Optional<Duration> timeout(final Bytes argument) {
    final double seconds =
        Numbers.parseDouble(argument)
            .orElseThrow(
                () -> new MuninnCommandException("timeout is not a float or out of range"));
    if (seconds < 0) {
      throw new MuninnCommandException("timeout is negative");
    }
    if (seconds > MAX_TIMEOUT_SECONDS) {
      throw new MuninnCommandException("timeout is out of range");
    }
    return seconds == 0
        ? Optional.empty()
        : Optional.of(Duration.ofNanos((long) Math.ceil(seconds * 1e9)));
  }

  static String keyword(final Bytes argument) {
    return argument.toString().toUpperCase(Locale.ROOT);
  }

  static MuninnCommandException syntaxError() {
    return new MuninnCommandException("syntax error");
  }

  static MuninnCommandException wrongArity(final String command) {
    return new MuninnCommandException(
        "wrong number of arguments for '" + command.toLowerCase(Locale.ROOT) + "' command");
  }

  /** Splits off as many keys as the first argument says. */
  static List<Bytes> countedKeys(
      final List<Bytes> arguments,
      final MuninnCommandException notPositive,
      final MuninnCommandException tooMany) {
    final long count = integer(arguments.getFirst());
    if (count < 1) {
      throw notPositive;
    }
    if (count >= arguments.size()) {
      throw tooMany;
    }
    return arguments.subList(1, (int) count + 1);
  }
}
