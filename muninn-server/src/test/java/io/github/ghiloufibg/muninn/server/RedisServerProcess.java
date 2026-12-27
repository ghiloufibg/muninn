package io.github.ghiloufibg.muninn.server;

import io.github.ghiloufibg.muninn.client.MuninnClient;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.ServerSocket;
import java.time.Duration;

/** A throwaway real Redis, used as the reference for reply parity. */
final class RedisServerProcess implements AutoCloseable {

  private static final int CONNECT_ATTEMPTS = 100;

  private final Process process;
  private final int port;

  private RedisServerProcess(final Process process, final int port) {
    this.process = process;
    this.port = port;
  }

  static RedisServerProcess start() throws IOException {
    final int port = freePort();
    final Process process =
        new ProcessBuilder(
                "redis-server",
                "--port",
                Integer.toString(port),
                "--save",
                "",
                "--appendonly",
                "no")
            .redirectErrorStream(true)
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .start();
    return new RedisServerProcess(process, port);
  }

  MuninnClient connect() throws InterruptedException {
    for (int attempt = 1; ; attempt++) {
      try {
        return MuninnClient.connect("127.0.0.1", port, Duration.ofSeconds(10));
      } catch (final UncheckedIOException notReady) {
        if (attempt == CONNECT_ATTEMPTS) {
          throw notReady;
        }
        Thread.sleep(50);
      }
    }
  }

  @Override
  public void close() {
    process.destroy();
  }

  private static int freePort() throws IOException {
    try (ServerSocket socket = new ServerSocket(0)) {
      return socket.getLocalPort();
    }
  }
}
