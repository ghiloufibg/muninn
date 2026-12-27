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

class RequestDecoderTest {

  @Test
  void requests_decode_when_split_at_every_position() {
    final String input =
        "*2\r\n$3\r\nGET\r\n$2\r\n\r\n\r\nPING  hello\r\n*0\r\n\r\n*1\r\n$4\r\nQUIT\r\n";
    final List<List<Bytes>> expected =
        List.of(
            List.of(Bytes.of("GET"), Bytes.of("\r\n")),
            List.of(Bytes.of("PING"), Bytes.of("hello")),
            List.of(Bytes.of("QUIT")));

    for (int split = 0; split <= input.length(); split++) {
      final RequestDecoder decoder = new RequestDecoder(RespLimits.DEFAULT);
      final List<List<Bytes>> requests =
          new ArrayList<>(decode(decoder, input.substring(0, split)));
      requests.addAll(decode(decoder, input.substring(split)));
      assertThat(requests).as("split at %d", split).isEqualTo(expected);
    }
  }

  @Test
  void requests_must_be_flat_arrays_of_bulk_strings() {
    for (final String input : List.of("*1\r\n:1\r\n", "*1\r\n*1\r\n$1\r\na\r\n", "*1\r\n$-1\r\n")) {
      final RequestDecoder decoder = new RequestDecoder(RespLimits.DEFAULT);
      assertThatThrownBy(() -> decode(decoder, input))
          .as(input)
          .isInstanceOf(MuninnProtocolException.class);
    }
  }

  @Test
  void many_inline_requests_do_not_count_as_one_frame() {
    final RequestDecoder decoder = new RequestDecoder(new RespLimits(16, 100, 4, 1, 20));

    assertThat(decode(decoder, "PING\r\n".repeat(50))).hasSize(50);
  }

  private static List<List<Bytes>> decode(final RequestDecoder decoder, final String input) {
    final byte[] bytes = input.getBytes(StandardCharsets.UTF_8);
    decoder.feed(bytes, 0, bytes.length);
    final List<List<Bytes>> requests = new ArrayList<>();
    Optional<List<Bytes>> request = decoder.next();
    while (request.isPresent()) {
      requests.add(request.get());
      request = decoder.next();
    }
    return requests;
  }
}
