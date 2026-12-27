package io.github.ghiloufibg.muninn.protocol;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.core.exception.MuninnProtocolException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class Resp3CodecTest {

  private static final Resp KEY = Resp.bulk("k");
  private static final Resp SCORE = new Resp.DoubleReply(1.5);

  @Test
  void every_type_has_its_own_encoding_in_resp3() {
    assertThat(encode(ProtocolVersion.RESP3, new Resp.MapReply(List.of(KEY, SCORE))))
        .isEqualTo("%1\r\n$1\r\nk\r\n,1.5\r\n");
    assertThat(encode(ProtocolVersion.RESP3, new Resp.SetReply(List.of(KEY))))
        .isEqualTo("~1\r\n$1\r\nk\r\n");
    assertThat(encode(ProtocolVersion.RESP3, Resp.push(KEY))).isEqualTo(">1\r\n$1\r\nk\r\n");
    assertThat(encode(ProtocolVersion.RESP3, new Resp.PairsReply(List.of(KEY, SCORE))))
        .isEqualTo("*1\r\n*2\r\n$1\r\nk\r\n,1.5\r\n");
    assertThat(encode(ProtocolVersion.RESP3, new Resp.TextReply(Bytes.of("hi"))))
        .isEqualTo("=6\r\ntxt:hi\r\n");
    assertThat(encode(ProtocolVersion.RESP3, Resp.NullReply.ARRAY)).isEqualTo("_\r\n");
    assertThat(encode(ProtocolVersion.RESP3, new Resp.DoubleReply(Double.NEGATIVE_INFINITY)))
        .isEqualTo(",-inf\r\n");
  }

  @Test
  void resp2_gets_the_closest_equivalent() {
    assertThat(encode(ProtocolVersion.RESP2, new Resp.MapReply(List.of(KEY, SCORE))))
        .isEqualTo("*2\r\n$1\r\nk\r\n$3\r\n1.5\r\n");
    assertThat(encode(ProtocolVersion.RESP2, new Resp.PairsReply(List.of(KEY, SCORE))))
        .isEqualTo("*2\r\n$1\r\nk\r\n$3\r\n1.5\r\n");
    assertThat(encode(ProtocolVersion.RESP2, new Resp.TextReply(Bytes.of("hi"))))
        .isEqualTo("$2\r\nhi\r\n");
    assertThat(encode(ProtocolVersion.RESP2, Resp.NullReply.ARRAY)).isEqualTo("*-1\r\n");
  }

  @Test
  void values_survive_being_split_at_any_byte() {
    final Resp value =
        new Resp.MapReply(
            List.of(
                KEY,
                new Resp.SetReply(List.of(SCORE, Resp.NullReply.BULK)),
                new Resp.TextReply(Bytes.of("a\r\nb")),
                Resp.push(new Resp.MapReply(List.of()), new Resp.SetReply(List.of()))));
    final byte[] encoded =
        encode(ProtocolVersion.RESP3, value).getBytes(StandardCharsets.ISO_8859_1);
    final RespDecoder decoder = new RespDecoder(RespLimits.DEFAULT);
    final List<Resp> decoded = new ArrayList<>();
    for (final byte each : encoded) {
      decoder.feed(new byte[] {each}, 0, 1);
      final Optional<Resp> next = decoder.next();
      next.ifPresent(decoded::add);
    }
    assertThat(decoded).containsExactly(value);
  }

  @Test
  void malformed_values_are_refused() {
    for (final String input : List.of(",abc\r\n", "%-5\r\n", "%2147483647\r\n", "=2\r\nhi\r\n")) {
      final byte[] bytes = input.getBytes(StandardCharsets.US_ASCII);
      final RespDecoder decoder = new RespDecoder(RespLimits.DEFAULT);
      decoder.feed(bytes, 0, bytes.length);
      assertThatThrownBy(decoder::next).as(input).isInstanceOf(MuninnProtocolException.class);
    }
  }

  private static String encode(final ProtocolVersion version, final Resp value) {
    final RespEncoder encoder = new RespEncoder();
    encoder.useVersion(version);
    encoder.encode(value);
    return StandardCharsets.ISO_8859_1.decode(encoder.contents()).toString();
  }
}
