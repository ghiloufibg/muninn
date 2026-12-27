package io.github.ghiloufibg.muninn.store;

import io.github.ghiloufibg.muninn.core.Bytes;

/** Told about every key that was created or modified. Must not touch the keyspace itself. */
@FunctionalInterface
public interface WriteListener {
  void onWrite(int database, Bytes key);
}
