package io.github.ghiloufibg.muninn.server;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.store.Db;
import java.util.List;
import java.util.stream.Stream;

/** Lets a handler log something other than the literal command it executed. */
final class Propagation {

  private List<Bytes> replacement;

  void replaceWith(final String name, final Bytes... arguments) {
    replacement = Stream.concat(Stream.of(Bytes.of(name)), Stream.of(arguments)).toList();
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
  List<Bytes> take(final List<Bytes> executed) {
    final List<Bytes> chosen = replacement == null ? executed : replacement;
    replacement = null;
    return chosen;
  }
}
