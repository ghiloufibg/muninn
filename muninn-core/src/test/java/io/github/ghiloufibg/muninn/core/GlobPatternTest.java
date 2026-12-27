package io.github.ghiloufibg.muninn.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

class GlobPatternTest {

  @Test
  void wildcards_match_like_redis() {
    assertMatches("*", "", "anything");
    assertMatches("h?llo", "hello", "hallo");
    assertMatches("h*llo", "hllo", "heeeello");
    assertMatches("news.*.eu", "news.sport.eu", "news..eu");
    assertRejects("h?llo", "hllo", "hello!");
    assertRejects("news.*.eu", "news.eu", "news.sport.us");
  }

  @Test
  void classes_ranges_and_negation_match() {
    assertMatches("h[ae]llo", "hello", "hallo");
    assertMatches("h[a-c]llo", "hbllo");
    assertMatches("h[c-a]llo", "hbllo");
    assertMatches("h[^e]llo", "hallo");
    assertRejects("h[ae]llo", "hillo");
    assertRejects("h[^e]llo", "hello");
  }

  @Test
  void escapes_make_special_characters_literal() {
    assertMatches("a\\*b", "a*b");
    assertMatches("[\\]]", "]");
    assertMatches("tail\\", "tail\\");
    assertRejects("a\\*b", "aXb");
  }

  @Test
  void many_stars_do_not_backtrack_exponentially() {
    final GlobPattern pattern = GlobPattern.compile(Bytes.of("a*".repeat(50) + "b"));

    Assertions.assertTimeoutPreemptively(
        Duration.ofSeconds(5),
        () -> assertThat(pattern.matches(Bytes.of("a".repeat(5_000)))).isFalse());
  }

  private static void assertMatches(final String pattern, final String... texts) {
    for (final String text : texts) {
      assertThat(GlobPattern.compile(Bytes.of(pattern)).matches(Bytes.of(text))).as(text).isTrue();
    }
  }

  private static void assertRejects(final String pattern, final String... texts) {
    for (final String text : texts) {
      assertThat(GlobPattern.compile(Bytes.of(pattern)).matches(Bytes.of(text))).as(text).isFalse();
    }
  }
}
