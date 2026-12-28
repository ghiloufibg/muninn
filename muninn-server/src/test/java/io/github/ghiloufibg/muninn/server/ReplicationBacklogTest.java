package io.github.ghiloufibg.muninn.server;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class ReplicationBacklogTest {

  @Test
  void it_returns_exactly_what_followed_an_offset_while_it_still_can() {
    final String history = "abcdefghijklmnopqrstuvwxyz".repeat(4);
    for (int step = 1; step <= 25; step++) {
      final ReplicationBacklog backlog = new ReplicationBacklog(10, 0);
      for (int end = step; end <= history.length(); end += step) {
        backlog.append(bytes(history.substring(end - step, end)));
        for (int offset = 0; offset <= end; offset++) {
          final Optional<String> expected =
              offset < end - 10 ? Optional.empty() : Optional.of(history.substring(offset, end));
          assertThat(since(backlog, offset)).isEqualTo(expected);
        }
        assertThat(since(backlog, end + 1)).isEmpty();
        assertThat(since(backlog, -1)).isEmpty();
      }
    }
  }

  @Test
  void it_can_start_anywhere_but_knows_nothing_from_before() {
    final ReplicationBacklog backlog = new ReplicationBacklog(10, 1_003);
    assertThat(since(backlog, 1_003)).contains("");
    backlog.append(bytes("abcdef"));
    assertThat(since(backlog, 1_003)).contains("abcdef");
    assertThat(since(backlog, 1_002)).isEmpty();
    backlog.append(bytes("ghijklmn"));
    assertThat(since(backlog, 1_006)).isEmpty();
    assertThat(since(backlog, 1_007)).contains("efghijklmn");
    assertThat(backlog.end()).isEqualTo(1_017);
  }

  private static Optional<String> since(final ReplicationBacklog backlog, final long offset) {
    return backlog.since(offset).map(data -> new String(data, StandardCharsets.US_ASCII));
  }

  private static byte[] bytes(final String text) {
    return text.getBytes(StandardCharsets.US_ASCII);
  }
}
