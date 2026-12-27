package io.github.ghiloufibg.muninn.cli;

import io.github.ghiloufibg.muninn.client.MuninnClient;
import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.core.exception.MuninnCommandException;
import io.github.ghiloufibg.muninn.protocol.Resp;
import java.io.BufferedReader;
import java.io.Console;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** Sends one command, or reads commands line by line until the input ends. */
final class Repl {

  private static final Set<String> EXIT_COMMANDS = Set.of("QUIT", "EXIT");
  private static final Set<String> SUBSCRIBE_COMMANDS = Set.of("SUBSCRIBE", "PSUBSCRIBE");

  private final MuninnClient client;
  private final PrintStream out;

  private Repl(final MuninnClient client, final PrintStream out) {
    this.client = client;
    this.out = out;
  }

  static int run(final List<String> arguments, final InputStream input, final PrintStream out) {
    String host = "127.0.0.1";
    int port = 6379;
    int next = 0;
    while (next + 1 < arguments.size() && Set.of("-h", "-p").contains(arguments.get(next))) {
      if (arguments.get(next).equals("-h")) {
        host = arguments.get(next + 1);
      } else {
        port = parsePort(arguments.get(next + 1));
      }
      next += 2;
    }
    // No timeout, because blocking commands and subscriptions may wait forever.
    try (MuninnClient client = MuninnClient.connect(host, port, Duration.ZERO)) {
      final Repl repl = new Repl(client, out);
      if (next < arguments.size()) {
        final List<Bytes> command =
            arguments.subList(next, arguments.size()).stream().map(Bytes::of).toList();
        return repl.execute(command) ? 0 : 1;
      }
      repl.readCommands(input, isInteractive() ? host + ":" + port + "> " : "");
      return 0;
    }
  }

  private void readCommands(final InputStream input, final String prompt) {
    final BufferedReader lines =
        new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8));
    try {
      out.print(prompt);
      out.flush();
      String line = lines.readLine();
      while (line != null && executeLine(line)) {
        out.print(prompt);
        out.flush();
        line = lines.readLine();
      }
    } catch (final IOException failure) {
      throw new UncheckedIOException(failure);
    }
  }

  /** Returns false once the user wants to leave. */
  private boolean executeLine(final String line) {
    final List<Bytes> command;
    try {
      command = CommandLine.split(line);
    } catch (final MuninnCommandException error) {
      out.println(error.getMessage());
      return true;
    }
    if (command.isEmpty()) {
      return true;
    }
    if (EXIT_COMMANDS.contains(nameOf(command))) {
      return false;
    }
    execute(command);
    return true;
  }

  private boolean execute(final List<Bytes> command) {
    final Resp reply = client.call(command);
    out.println(ReplyFormatter.format(reply));
    if (reply instanceof Resp.ErrorReply) {
      return false;
    }
    if (SUBSCRIBE_COMMANDS.contains(nameOf(command))) {
      printMessages();
    }
    return true;
  }

  /** A subscribed connection only receives from here on, until the user interrupts it. */
  private void printMessages() {
    while (true) {
      out.println(ReplyFormatter.format(client.read()));
      out.flush();
    }
  }

  private static String nameOf(final List<Bytes> command) {
    return command.getFirst().toString().toUpperCase(Locale.ROOT);
  }

  private static boolean isInteractive() {
    final Console console = System.console();
    return console != null && console.isTerminal();
  }

  private static int parsePort(final String text) {
    try {
      return Integer.parseInt(text);
    } catch (final NumberFormatException _) {
      throw new MuninnCommandException("invalid port '" + text + "'");
    }
  }
}
