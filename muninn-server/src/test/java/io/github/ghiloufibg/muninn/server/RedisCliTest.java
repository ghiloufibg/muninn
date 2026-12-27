package io.github.ghiloufibg.muninn.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/** Acceptance test for the codec. Skipped where redis-cli is not installed. */
class RedisCliTest {

  @Test
  void redis_cli_can_talk_to_the_server() throws IOException, InterruptedException {
    assumeTrue(isInstalled("redis-cli"), "redis-cli is not installed");
    try (ServerFixture fixture = ServerFixture.start()) {
      assertThat(redisCli(fixture, "PING")).isEqualTo("PONG");
      assertThat(redisCli(fixture, "SET", "greeting", "hello world")).isEqualTo("OK");
      assertThat(redisCli(fixture, "GET", "greeting")).isEqualTo("hello world");
      assertThat(redisCli(fixture, "EXISTS", "greeting", "other")).isEqualTo("1");
      assertThat(redisCli(fixture, "KEYS", "gr*")).isEqualTo("greeting");
      assertThat(redisCli(fixture, "NOPE")).startsWith("ERR unknown command");
    }
  }

  static boolean isInstalled(final String program) {
    return Stream.of(System.getenv("PATH").split(File.pathSeparator))
        .anyMatch(directory -> Files.isExecutable(Path.of(directory, program)));
  }

  private static String redisCli(final ServerFixture fixture, final String... arguments)
      throws IOException, InterruptedException {
    final List<String> command =
        new ArrayList<>(List.of("redis-cli", "-p", Integer.toString(fixture.server().port())));
    command.addAll(List.of(arguments));
    final Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
    final String output =
        new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    process.waitFor();
    return output.trim();
  }
}
