package io.github.ghiloufibg.muninn.core;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class BytesTest {

  @Test
  void equality_and_hash_follow_content() {
    assertThat(Bytes.of("raven")).isEqualTo(Bytes.of("raven")).hasSameHashCodeAs(Bytes.of("raven"));
    assertThat(Bytes.of("raven")).isNotEqualTo(Bytes.of("Raven"));
  }

  @Test
  void arbitrary_binary_content_is_preserved() {
    final byte[] binary = {0, (byte) 0xff, '\r', '\n', (byte) 0x80};

    assertThat(Bytes.wrap(binary).array()).containsExactly(binary);
    assertThat(Bytes.wrap(binary)).isNotEqualTo(Bytes.wrap(new byte[] {0, (byte) 0xff}));
  }

  @Test
  void ordering_treats_bytes_as_unsigned() {
    assertThat(Bytes.wrap(new byte[] {(byte) 0x80})).isGreaterThan(Bytes.wrap(new byte[] {0x7f}));
    assertThat(Bytes.of("a")).isLessThan(Bytes.of("ab"));
  }

  @Test
  void slice_and_concat_build_new_values() {
    assertThat(Bytes.of("muninn").slice(1, 3)).isEqualTo(Bytes.of("un"));
    assertThat(Bytes.of("mun").concat(Bytes.of("inn"))).isEqualTo(Bytes.of("muninn"));
    assertThat(Bytes.of("a").slice(1, 1)).isSameAs(Bytes.EMPTY);
  }
}
