package io.github.ghiloufibg.muninn.cli;

import io.github.ghiloufibg.muninn.client.MuninnClient;
import io.github.ghiloufibg.muninn.core.TlsClient;
import io.github.ghiloufibg.muninn.core.exception.MuninnCommandException;
import io.github.ghiloufibg.muninn.protocol.Resp;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;

/** Where and how the client connects, followed by the command to run, if any. */
record ConnectionOptions(
    String host,
    int port,
    Optional<String> password,
    boolean encrypted,
    Optional<Path> trustedCertificates,
    List<String> command) {

  private static final String PASSWORD_VARIABLE = "MUNINN_PASSWORD";

  static ConnectionOptions parse(final List<String> arguments) {
    String host = "127.0.0.1";
    int port = 6379;
    Optional<String> password = Optional.ofNullable(System.getenv(PASSWORD_VARIABLE));
    boolean encrypted = false;
    Optional<Path> trustedCertificates = Optional.empty();
    int next = 0;
    while (next < arguments.size() && arguments.get(next).startsWith("-")) {
      final String option = arguments.get(next++);
      if (option.equals("--tls")) {
        encrypted = true;
        continue;
      }
      if (next == arguments.size()) {
        throw new MuninnCommandException("option '" + option + "' needs a value");
      }
      final String value = arguments.get(next++);
      switch (option) {
        case "-h" -> host = value;
        case "-p" -> port = parsePort(value);
        case "-a" -> password = Optional.of(value);
        case "--cacert" -> trustedCertificates = Optional.of(Path.of(value));
        default -> throw new MuninnCommandException("unknown option '" + option + "'");
      }
    }
    return new ConnectionOptions(
        host,
        port,
        password,
        encrypted || trustedCertificates.isPresent(),
        trustedCertificates,
        arguments.subList(next, arguments.size()));
  }

  MuninnClient connect() {
    // No timeout, because blocking commands and subscriptions may wait forever.
    final MuninnClient client =
        encrypted
            ? MuninnClient.connectSecurely(
                host, port, Duration.ZERO, TlsClient.trusting(trustedCertificates))
            : MuninnClient.connect(host, port, Duration.ZERO);
    if (password.isPresent()
        && client.call("AUTH", password.get()) instanceof Resp.ErrorReply error) {
      client.close();
      throw new MuninnCommandException(error.message());
    }
    return client;
  }

  private static int parsePort(final String text) {
    try {
      return Integer.parseInt(text);
    } catch (final NumberFormatException _) {
      throw new MuninnCommandException("invalid port '" + text + "'");
    }
  }
}
