package io.github.ghiloufibg.muninn.store;

import io.github.ghiloufibg.muninn.core.Bytes;

/**
 * Told about every change to a key, right after it happened. Must not touch the keyspace itself.
 */
@FunctionalInterface
public interface ChangeListener {

  enum Change {
    WRITTEN,
    REMOVED,
    EXPIRY_SET,
    EXPIRY_CLEARED,
    RENAMED_FROM,
    RENAMED_TO,
    /** Removed by the store itself, which no command accounts for. */
    EXPIRED,
    /** Removed by the store itself, which no command accounts for. */
    EVICTED
  }

  void onChange(int database, Bytes key, Change change);
}
