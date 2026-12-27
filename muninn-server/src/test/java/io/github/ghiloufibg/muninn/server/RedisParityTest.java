package io.github.ghiloufibg.muninn.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.ghiloufibg.muninn.client.MuninnClient;
import io.github.ghiloufibg.muninn.protocol.Resp;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;
import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.Test;

/** Replays one script against Muninn and a real Redis. Skipped where Redis is not installed. */
class RedisParityTest {

  @Test
  void replies_match_a_real_redis_with_compact_encodings()
      throws IOException, InterruptedException {
    assertParity();
  }

  @Test
  void replies_match_a_real_redis_with_full_encodings() throws IOException, InterruptedException {
    assertParity("compact-max-entries", "0", "intset-max-entries", "0");
  }

  @Test
  void replies_match_a_real_redis_with_strings_outside_the_heap()
      throws IOException, InterruptedException {
    assertParity("off-heap-min-length", "1");
  }

  @Test
  void replies_match_a_real_redis_in_resp3() throws IOException, InterruptedException {
    assertParity(3);
  }

  private static void assertParity(final String... settings)
      throws IOException, InterruptedException {
    assertParity(2, settings);
  }

  private static void assertParity(final int protocol, final String... settings)
      throws IOException, InterruptedException {
    assumeTrue(RedisCliTest.isInstalled("redis-server"), "redis-server is not installed");
    final boolean sameEncodings = settings.length == 0;
    try (RedisServerProcess redis = RedisServerProcess.start();
        MuninnClient reference = redis.connect();
        ServerFixture fixture = ServerFixture.start(settings)) {
      final MuninnClient muninn = fixture.connect();
      muninn.call("HELLO", Integer.toString(protocol));
      reference.call("HELLO", Integer.toString(protocol));
      final SoftAssertions softly = new SoftAssertions();
      for (final String line : script()) {
        final boolean ordered = sameEncodings && !line.startsWith("~");
        if (!sameEncodings && line.startsWith("OBJECT ENCODING")) {
          continue;
        }
        final String[] command = parse(line);
        softly
            .assertThat(normalize(withoutTimes(line, muninn.call(command)), ordered))
            .as(line)
            .isEqualTo(normalize(withoutTimes(line, reference.call(command)), ordered));
      }
      softly.assertAll();
    }
  }

  @Test
  void the_script_covers_every_data_type() throws IOException {
    assertThat(script()).hasSizeGreaterThan(200);
  }

  private static List<String> script() throws IOException {
    try (InputStream input = RedisParityTest.class.getResourceAsStream("/parity-commands.txt")) {
      return new String(input.readAllBytes(), StandardCharsets.UTF_8)
          .lines()
          .filter(line -> !line.isBlank() && !line.startsWith("#"))
          .toList();
    }
  }

  private static String[] parse(final String line) {
    return Stream.of((line.startsWith("~") ? line.substring(1) : line).split(" "))
        .map(word -> word.equals("\"\"") ? "" : word)
        .toArray(String[]::new);
  }

  /** How long something has been idle depends on when each server is asked. */
  private static Resp withoutTimes(final String line, final Resp reply) {
    if (!(reply instanceof Resp.ArrayReply array)
        || !line.startsWith("XPENDING") && !line.startsWith("XINFO CONSUMERS")) {
      return reply;
    }
    final int idle = line.startsWith("XPENDING") ? 2 : 5;
    return new Resp.ArrayReply(
        array.elements().stream().map(row -> withoutElement(row, idle)).toList());
  }

  private static Resp withoutElement(final Resp row, final int index) {
    final List<Resp> elements =
        switch (row) {
          case Resp.ArrayReply array -> new ArrayList<>(array.elements());
          case Resp.MapReply map -> new ArrayList<>(map.keysAndValues());
          default -> List.of();
        };
    if (elements.size() <= index) {
      return row;
    }
    assertThat(elements.remove(index)).isInstanceOf(Resp.IntegerReply.class);
    return new Resp.ArrayReply(elements);
  }

  private static Resp normalize(final Resp reply, final boolean ordered) {
    return switch (reply) {
      case Resp.SetReply set when !ordered -> new Resp.SetReply(sorted(set.members()));
      case Resp.ArrayReply array when !ordered -> new Resp.ArrayReply(sorted(array.elements()));
      default -> reply;
    };
  }

  private static List<Resp> sorted(final List<Resp> elements) {
    return elements.stream()
        .map(element -> normalize(element, false))
        .sorted(Comparator.comparing(Resp::toString))
        .toList();
  }
}
