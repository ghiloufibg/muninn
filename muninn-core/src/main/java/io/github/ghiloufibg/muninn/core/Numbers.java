package io.github.ghiloufibg.muninn.core;

import java.math.BigDecimal;
import java.util.Locale;
import java.util.OptionalDouble;
import java.util.OptionalLong;

public final class Numbers {

  private static final int MAX_LONG_DIGITS = 20;
  private static final double PLAIN_MAX = 1e17;
  private static final double PLAIN_MIN = 1e-5;

  private Numbers() {}

  /** Parses only the canonical form, so that formatting the result gives back the same bytes. */
  public static OptionalLong parseLong(final Bytes text) {
    final int length = text.length();
    if (length == 0 || length > MAX_LONG_DIGITS) {
      return OptionalLong.empty();
    }
    final boolean negative = text.byteAt(0) == '-';
    final int firstDigit = negative ? 1 : 0;
    if (firstDigit == length) {
      return OptionalLong.empty();
    }
    if (text.byteAt(firstDigit) == '0' && length > 1) {
      return OptionalLong.empty();
    }
    // Accumulates negatively because Long.MIN_VALUE has no positive counterpart.
    long value = 0;
    for (int i = firstDigit; i < length; i++) {
      final int digit = text.byteAt(i) - '0';
      if (digit < 0 || digit > 9 || value < (Long.MIN_VALUE + digit) / 10) {
        return OptionalLong.empty();
      }
      value = value * 10 - digit;
    }
    if (negative) {
      return OptionalLong.of(value);
    }
    return value == Long.MIN_VALUE ? OptionalLong.empty() : OptionalLong.of(-value);
  }

  public static OptionalDouble parseDouble(final Bytes text) {
    final String value = text.toString();
    return switch (value.toLowerCase(Locale.ROOT)) {
      case "inf", "+inf", "infinity", "+infinity" -> OptionalDouble.of(Double.POSITIVE_INFINITY);
      case "-inf", "-infinity" -> OptionalDouble.of(Double.NEGATIVE_INFINITY);
      default -> parseFinite(value);
    };
  }

  public static String format(final double value) {
    if (Double.isInfinite(value)) {
      return value > 0 ? "inf" : "-inf";
    }
    final double magnitude = Math.abs(value);
    if (value == Math.rint(value) && magnitude < PLAIN_MAX) {
      return Long.toString((long) value);
    }
    if (magnitude >= PLAIN_MIN && magnitude < PLAIN_MAX) {
      return new BigDecimal(Double.toString(value)).stripTrailingZeros().toPlainString();
    }
    return scientific(value);
  }

  private static OptionalDouble parseFinite(final String value) {
    // Double.parseDouble also accepts surrounding blanks, hex floats and type suffixes.
    if (!value.matches("[+-]?(\\d+\\.?\\d*|\\.\\d+)([eE][+-]?\\d+)?")) {
      return OptionalDouble.empty();
    }
    final double parsed = Double.parseDouble(value);
    return Double.isInfinite(parsed) ? OptionalDouble.empty() : OptionalDouble.of(parsed);
  }

  private static String scientific(final double value) {
    final String[] parts = Double.toString(value).split("E");
    final String mantissa =
        parts[0].endsWith(".0") ? parts[0].substring(0, parts[0].length() - 2) : parts[0];
    final int exponent = Integer.parseInt(parts[1]);
    return mantissa
        + "e"
        + (exponent < 0 ? "-" : "+")
        + (Math.abs(exponent) < 10 ? "0" : "")
        + Math.abs(exponent);
  }
}
