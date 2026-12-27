package io.github.ghiloufibg.muninn.server;

import io.github.ghiloufibg.muninn.core.Bytes;
import java.util.List;
import java.util.stream.Stream;

/** Lets a handler log something other than the literal command it executed. */
final class Propagation {

  private List<Bytes> replacement;

  void replaceWith(final String name, final Bytes... arguments) {
    replacement = Stream.concat(Stream.of(Bytes.of(name)), Stream.of(arguments)).toList();
  }

  /** Returns what to log for a command, and resets for the next one. */
  List<Bytes> take(final List<Bytes> executed) {
    final List<Bytes> chosen = replacement == null ? executed : replacement;
    replacement = null;
    return chosen;
  }
}
