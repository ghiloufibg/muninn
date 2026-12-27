package io.github.ghiloufibg.muninn.store;

import io.github.ghiloufibg.muninn.core.Bytes;

/** Told about keys the store removes on its own, which no command accounts for. */
@FunctionalInterface
public interface RemovalListener {

  enum Reason {
    EXPIRED,
    EVICTED
  }

  void onRemoval(int database, Bytes key, Reason reason);
}
