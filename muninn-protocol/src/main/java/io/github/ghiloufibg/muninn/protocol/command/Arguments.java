package io.github.ghiloufibg.muninn.protocol.command;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.core.Numbers;
import io.github.ghiloufibg.muninn.core.exception.MuninnCommandException;
import java.math.BigDecimal;
import java.util.List;
import java.util.Locale;
import java.util.OptionalInt;

/** Conversions from raw arguments, with the error messages Redis clients expect. */
public final class Arguments {

  public static final String NOT_AN_INTEGER = "value is not an integer or out of range";
  public static final String NOT_A_FLOAT = "value is not a valid float";

  // Doubles span roughly 1e-324 to 1e308. Larger scales would only serve to exhaust memory.
  private static final int MAX_DECIMAL_SCALE = 400;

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
}
