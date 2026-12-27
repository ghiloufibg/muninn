package io.github.ghiloufibg.muninn.cli;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.core.exception.MuninnCommandException;
import io.github.ghiloufibg.muninn.server.MuninnServer;
import io.github.ghiloufibg.muninn.server.ServerConfig;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/** Runs a server until a client or a signal stops it. */
final class ServerLauncher {

  private static final String OPTION_PREFIX = "--";

  private ServerLauncher() {}

  static int run(final List<String> arguments) {
    final MuninnServer server = MuninnServer.start(ServerConfig.from(settings(arguments)));
    Runtime.getRuntime()
        .addShutdownHook(Thread.ofPlatform().name("muninn-shutdown").unstarted(server::close));
    return server.awaitStop() ? 0 : 1;
  }

  /** Options on the command line override those in the file. */
  static Map<String, String> settings(final List<String> arguments) {
    final Map<String, String> settings = new HashMap<>();
    int next = 0;
    if (!arguments.isEmpty() && !arguments.getFirst().startsWith(OPTION_PREFIX)) {
      settings.putAll(readFile(Path.of(arguments.getFirst())));
      next = 1;
    }
    for (; next < arguments.size(); next += 2) {
      final String option = arguments.get(next);
      if (!option.startsWith(OPTION_PREFIX) || next + 1 == arguments.size()) {
        throw new MuninnCommandException("expected '--setting value' at '" + option + "'");
      }
      settings.put(option.substring(OPTION_PREFIX.length()), arguments.get(next + 1));
    }
    return settings;
  }

  private static Map<String, String> readFile(final Path file) {
    final Map<String, String> settings = new HashMap<>();
    try {
      for (final String line : Files.readAllLines(file)) {
        if (line.isBlank() || line.stripLeading().startsWith("#")) {
          continue;
        }
        final List<Bytes> words = CommandLine.split(line);
        if (words.size() < 2) {
          throw new MuninnCommandException("setting without a value: " + line);
        }
        settings.put(
            words.getFirst().toString(),
            words.stream().skip(1).map(Bytes::toString).collect(Collectors.joining(" ")));
      }
    } catch (final NoSuchFileException _) {
      throw new MuninnCommandException("no such file: " + file);
    } catch (final IOException failure) {
      throw new UncheckedIOException(failure);
    }
    return settings;
  }
}
