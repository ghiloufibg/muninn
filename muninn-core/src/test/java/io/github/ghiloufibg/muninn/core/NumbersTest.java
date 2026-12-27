package io.github.ghiloufibg.muninn.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;

class NumbersTest {

  @Test
  void canonical_integers_round_trip() {
    for (final long value : new long[] {0, 7, -7, 1234567890123L, Long.MAX_VALUE, Long.MIN_VALUE}) {
      assertThat(Numbers.parseLong(Bytes.of(value))).hasValue(value);
    }
  }

  @Test
  void non_canonical_integers_are_rejected() {
    for (final String text :
        List.of(
            "",
            "-",
            "+1",
            "01",
            "-0",
            "1 ",
            "1a",
            "9223372036854775808",
            "-9223372036854775809",
            "99999999999999999999")) {
      assertThat(Numbers.parseLong(Bytes.of(text))).as(text).isEmpty();
    }
  }

  @Test
  void doubles_parse_including_infinities() {
    assertThat(Numbers.parseDouble(Bytes.of("3.5"))).hasValue(3.5);
    assertThat(Numbers.parseDouble(Bytes.of("-1e3"))).hasValue(-1000);
    assertThat(Numbers.parseDouble(Bytes.of("+inf"))).hasValue(Double.POSITIVE_INFINITY);
    assertThat(Numbers.parseDouble(Bytes.of("-INF"))).hasValue(Double.NEGATIVE_INFINITY);
  }

  @Test
  void malformed_doubles_are_rejected() {
    for (final String text : List.of("", " 1", "nan", "0x1p3", "1d", "1e999", ".", "1.2.3")) {
      assertThat(Numbers.parseDouble(Bytes.of(text))).as(text).isEmpty();
    }
  }

  @Test
  void doubles_format_without_needless_digits() {
    assertThat(Numbers.format(3)).isEqualTo("3");
    assertThat(Numbers.format(0.1)).isEqualTo("0.1");
    assertThat(Numbers.format(-2.50)).isEqualTo("-2.5");
    assertThat(Numbers.format(1e20)).isEqualTo("1e+20");
    assertThat(Numbers.format(1.5e-7)).isEqualTo("1.5e-07");
    assertThat(Numbers.format(Double.NEGATIVE_INFINITY)).isEqualTo("-inf");
  }
}
