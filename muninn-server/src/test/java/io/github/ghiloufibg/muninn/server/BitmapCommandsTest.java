package io.github.ghiloufibg.muninn.server;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.protocol.Resp;
import io.github.ghiloufibg.muninn.store.RString;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;

class BitmapCommandsTest {

  private final EngineHarness harness = new EngineHarness();
  private final EngineHarness.Client client = harness.connect();

  @Test
  void long_bitmaps_of_different_lengths_are_combined_bit_by_bit() {
    final Random random = new Random(5);
    final byte[] left = new byte[20_000];
    final byte[] right = new byte[8_195];
    random.nextBytes(left);
    random.nextBytes(right);
    harness.keyspace().db(0).put(Bytes.of("left"), RString.owning(left.clone()));
    harness.keyspace().db(0).put(Bytes.of("right"), RString.owning(right.clone()));

    for (final String operation : List.of("AND", "OR", "XOR")) {
      for (final String sources : List.of("left right", "right left")) {
        assertThat(client.run("BITOP " + operation + " result " + sources))
            .isEqualTo(Resp.integer(left.length));
        final byte[] result = ((Resp.BulkString) client.run("GET result")).value().array();
        for (int i = 0; i < left.length; i++) {
          final int other = i < right.length ? right[i] : 0;
          final int expected =
              switch (operation) {
                case "AND" -> left[i] & other;
                case "OR" -> left[i] | other;
                default -> left[i] ^ other;
              };
          assertThat(result[i]).isEqualTo((byte) expected);
        }
      }
    }
  }

  @Test
  void a_reply_keeps_the_content_from_when_it_was_given() {
    client.run("SETRANGE k 100 abc");
    client.run("MULTI");
    client.run("GET k");
    client.run("SETRANGE k 100 xyz");
    client.run("APPEND k !");
    client.run("GET k");
    assertThat(client.run("EXEC"))
        .isEqualTo(
            Resp.array(
                Resp.bulk("\0".repeat(100) + "abc"),
                Resp.integer(103),
                Resp.integer(104),
                Resp.bulk("\0".repeat(100) + "xyz!")));
  }

  @Test
  void a_field_that_does_not_fit_leaves_the_string_as_it_was() {
    client.run("SETRANGE k 100 abc");
    client.run("BITFIELD k OVERFLOW FAIL INCRBY u8 8000 300");
    assertThat(client.run("STRLEN k")).isEqualTo(Resp.integer(103));
  }
}
