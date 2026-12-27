package io.github.ghiloufibg.muninn.protocol;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.core.exception.MuninnProtocolException;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class RespDecoderTest {

  private static final String ALL_TYPES =
      "+OK\r\n-ERR bad\r\n:-42\r\n$5\r\na\r\nbc\r\n$0\r\n\r\n$-1\r\n*-1\r\n*0\r\n"
          + "*3\r\n$3\r\nSET\r\n*2\r\n:1\r\n*0\r\n$1\r\nx\r\n";

  private static final List<Resp> ALL_VALUES =
      List.of(
          new Resp.SimpleString("OK"),
          new Resp.ErrorReply("ERR bad"),
          Resp.integer(-42),
          Resp.bulk("a\r\nbc"),
          Resp.bulk(""),
          Resp.NullReply.BULK,
          Resp.NullReply.ARRAY,
          Resp.array(),
          Resp.array(Resp.bulk("SET"), Resp.array(Resp.integer(1), Resp.array()), Resp.bulk("x")));

  @Test
  void frames_decode_the_same_when_split_at_every_position() {
    final byte[] input = bytes(ALL_TYPES);
    for (int split = 0; split <= input.length; split++) {
      final RespDecoder decoder = new RespDecoder(RespLimits.DEFAULT);
      final List<Resp> values = new ArrayList<>();
      decoder.feed(input, 0, split);
      drain(decoder, values);
      decoder.feed(input, split, input.length - split);
      drain(decoder, values);

      assertThat(values).as("split at %d", split).isEqualTo(ALL_VALUES);
      assertThat(decoder.isBetweenValues()).isTrue();
      assertThat(decoder.consumedBytes()).isEqualTo(input.length);
    }
  }

  @Test
  void frames_decode_one_byte_at_a_time() {
    final RespDecoder decoder = new RespDecoder(RespLimits.DEFAULT);
    final List<Resp> values = new ArrayList<>();
    for (final byte next : bytes(ALL_TYPES)) {
      decoder.feed(new byte[] {next}, 0, 1);
      drain(decoder, values);
    }

    assertThat(values).isEqualTo(ALL_VALUES);
  }

  @Test
  void encoded_values_decode_to_themselves() {
    final RespEncoder encoder = new RespEncoder();
    ALL_VALUES.forEach(encoder::encode);

    assertThat(encoded(encoder)).isEqualTo(ALL_TYPES);
  }

  @Test
  void line_breaks_cannot_be_smuggled_into_errors() {
    final RespEncoder encoder = new RespEncoder();
    encoder.encode(Resp.error("ERR", "unknown 'x\r\n+OK'"));

    assertThat(encoded(encoder)).isEqualTo("-ERR unknown 'x  +OK'\r\n");
  }

  @Test
  void malformed_frames_are_rejected() {
    for (final String frame :
        List.of(
            "?\r\n",
            "\r\n",
            ":abc\r\n",
            ":\r\n",
            "$x\r\n",
            "$-2\r\n",
            "*-2\r\n",
            "$3\r\nabcde\r\n",
            "*1\r\n!\r\n")) {
      assertRejected(frame, RespLimits.DEFAULT);
    }
  }

  @Test
  void oversized_input_is_rejected_before_it_is_buffered() {
    final RespLimits limits = new RespLimits(16, 100, 4, 2, 150);
    assertRejected("$101\r\n", limits);
    assertRejected("*5\r\n", limits);
    assertRejected("+" + "x".repeat(17), limits);
    assertRejected("*1\r\n*1\r\n*1\r\n", limits);
    assertRejected("*2\r\n$90\r\n" + "x".repeat(90) + "\r\n$90\r\n", limits);
  }

  @Test
  void an_incomplete_frame_yields_nothing() {
    final RespDecoder decoder = new RespDecoder(RespLimits.DEFAULT);
    decoder.feed(bytes("*2\r\n$3\r\nGET\r\n$3\r\nke"), 0, 19);

    assertThat(decoder.next()).isEmpty();
    assertThat(decoder.isBetweenValues()).isFalse();
  }

  private static void assertRejected(final String frame, final RespLimits limits) {
    final RespDecoder decoder = new RespDecoder(limits);
    final byte[] input = bytes(frame);
    decoder.feed(input, 0, input.length);
    assertThatThrownBy(() -> drain(decoder, new ArrayList<>()))
        .as(frame)
        .isInstanceOf(MuninnProtocolException.class);
  }

  private static void drain(final RespDecoder decoder, final List<Resp> values) {
    Optional<Resp> value = decoder.next();
    while (value.isPresent()) {
      values.add(value.get());
      value = decoder.next();
    }
  }

  private static String encoded(final RespEncoder encoder) {
    final ByteArrayOutputStream output = new ByteArrayOutputStream();
    try {
      encoder.drainTo(output);
    } catch (final IOException failure) {
      throw new UncheckedIOException(failure);
    }
    return Bytes.wrap(output.toByteArray()).toString();
  }

  private static byte[] bytes(final String text) {
    return text.getBytes(StandardCharsets.UTF_8);
  }
}
