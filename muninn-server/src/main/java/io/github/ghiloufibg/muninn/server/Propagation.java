package io.github.ghiloufibg.muninn.server;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.store.Db;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

/** Lets a handler log something other than the literal command it executed. */
final class Propagation {

  private final List<List<Bytes>> replacements = new ArrayList<>();

  void replaceWith(final String name, final Bytes... arguments) {
    replacements.clear();
    add(name, arguments);
  }

  /** Like {@link #replaceWith}, but for one of several commands that replace a single one. */
  void add(final String name, final Bytes... arguments) {
    replacements.add(Stream.concat(Stream.of(Bytes.of(name)), Stream.of(arguments)).toList());
  }

  /**
   * Logs the outcome of giving a key an expiry. If that removed the key at once, the removal is
   * logged, because replaying ignores expiries and would let later commands find the old value.
   */
  void replaceWithExpiry(final Db db, final Bytes key, final long epochMillis) {
    if (db.contains(key)) {
      replaceWith("PEXPIREAT", key, Bytes.of(epochMillis));
    } else {
      replaceWith("DEL", key);
    }
  }

  /** Returns what to log for a command, and resets for the next one. */
  List<List<Bytes>> take(final List<Bytes> executed) {
    final List<List<Bytes>> chosen =
        replacements.isEmpty() ? List.of(executed) : List.copyOf(replacements);
    replacements.clear();
    return chosen;
  }
}
