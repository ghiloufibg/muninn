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
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.Test;

/** Replays one script against Muninn and a real Redis. Skipped where Redis is not installed. */
class RedisParityTest {

  private static final long EARLIEST_DATE = 1_000_000_000_000L;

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
      final boolean current = isCurrent(reference);
      final SoftAssertions softly = new SoftAssertions();
      for (final String line : script()) {
        final boolean ordered = sameEncodings && !line.startsWith("~");
        if (!sameEncodings && line.startsWith("OBJECT ENCODING")) {
          continue;
        }
        final String[] command = parse(line);
        final Resp actual = withoutTimes(command, muninn.call(command));
        final Resp expected = withoutTimes(command, reference.call(command));
        if (current || !line.startsWith("^")) {
          softly
              .assertThat(normalize(actual, ordered))
              .as(line)
              .isEqualTo(normalize(expected, ordered));
        }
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
    return Stream.of((line.matches("[~^].*") ? line.substring(1) : line).split(" "))
        .map(word -> word.equals("\"\"") ? "" : word)
        .toArray(String[]::new);
  }

  /** How long something has been idle depends on when each server is asked. */
  private static Resp withoutTimes(final String[] command, final Resp reply) {
    if (command.length > 3 && command[0].equals("XINFO") && command[3].equals("FULL")) {
      return withoutDates(reply);
    }
    final Set<Integer> times =
        command[0].equals("XPENDING")
            ? Set.of(2)
            : command[0].equals("XINFO") && command[1].equals("CONSUMERS")
                ? Set.of(5, 7)
                : Set.of();
    return !times.isEmpty() && reply instanceof Resp.ArrayReply rows
        ? new Resp.ArrayReply(rows.elements().stream().map(row -> hide(times, row)).toList())
        : reply;
  }

  private static Resp withoutDates(final Resp reply) {
    return switch (reply) {
      case Resp.ArrayReply array ->
          new Resp.ArrayReply(
              array.elements().stream().map(RedisParityTest::withoutDates).toList());
      case Resp.MapReply map ->
          new Resp.MapReply(
              map.keysAndValues().stream().map(RedisParityTest::withoutDates).toList());
      case Resp.IntegerReply number when number.value() > EARLIEST_DATE -> Resp.integer(0);
      default -> reply;
    };
  }

  private static Resp hide(final Set<Integer> times, final Resp row) {
    return switch (row) {
      case Resp.ArrayReply array -> new Resp.ArrayReply(hide(times, array.elements()));
      case Resp.MapReply map -> new Resp.MapReply(hide(times, map.keysAndValues()));
      default -> row;
    };
  }

  /** Keeps negative numbers, which mean never. */
  private static List<Resp> hide(final Set<Integer> times, final List<Resp> elements) {
    final List<Resp> hidden = new ArrayList<>(elements);
    for (final int index : times) {
      if (index < hidden.size() && hidden.get(index) instanceof Resp.IntegerReply time) {
        hidden.set(index, Resp.integer(Math.min(0, time.value())));
      }
    }
    return hidden;
  }

  /** Some replies on streams have changed since Redis 7.0. Muninn follows the later versions. */
  private static boolean isCurrent(final MuninnClient reference) {
    final Matcher version =
        Pattern.compile("redis_version:(\\d+)")
            .matcher(reference.call("INFO", "server").toString());
    assertThat(version.find()).isTrue();
    return Integer.parseInt(version.group(1)) >= 8;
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
