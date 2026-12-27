package io.github.ghiloufibg.muninn.cli;

import io.github.ghiloufibg.muninn.core.exception.MuninnCommandException;
import io.github.ghiloufibg.muninn.core.exception.MuninnPersistenceException;
import io.github.ghiloufibg.muninn.core.exception.MuninnProtocolException;
import java.io.IOException;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.util.List;

/** Entry point for both the server and the command-line client. */
public final class Muninn {

  private static final String USAGE =
      """
      Usage:
        muninn server [config-file] [--setting value]...
        muninn cli [-h host] [-p port] [-a password] [--tls] [--cacert file]
                   [command [argument]...]

      Without a command, the client reads commands from standard input.
      The password can also come from the environment variable MUNINN_PASSWORD.
      """;

  private Muninn() {}

  public static void main(final String[] arguments) {
    System.exit(run(List.of(arguments), System.out, System.err));
  }

  static int run(final List<String> arguments, final PrintStream out, final PrintStream err) {
    final String mode = arguments.isEmpty() ? "" : arguments.getFirst();
    try {
      return switch (mode) {
        case "server" -> ServerLauncher.run(arguments.subList(1, arguments.size()));
        case "cli" -> Repl.run(arguments.subList(1, arguments.size()), System.in, out);
        default -> {
          err.print(USAGE);
          yield 2;
        }
      };
    } catch (final MuninnCommandException
        | MuninnPersistenceException
        | MuninnProtocolException failure) {
      err.println("muninn: " + failure.getMessage());
      return 1;
    } catch (final UncheckedIOException failure) {
      final IOException cause = failure.getCause();
      err.println("muninn: " + (cause.getMessage() == null ? cause : cause.getMessage()));
      return 1;
    }
  }
}
