package io.github.ghiloufibg.muninn.server;

import io.github.ghiloufibg.muninn.core.Bytes;
import java.util.HashMap;
import java.util.Map;

/** Per-client state, confined to the execution thread. */
final class Session {

  record WatchedKey(int database, Bytes key) {}

  private final ReplyChannel replies;
  private final Map<WatchedKey, Long> watchedVersions = new HashMap<>();
  private Transaction transaction;
  private boolean closing;
  private int database;

  Session(final ReplyChannel replies) {
    this.replies = replies;
  }

  ReplyChannel replies() {
    return replies;
  }

  int database() {
    return database;
  }

  void selectDatabase(final int index) {
    database = index;
  }

  boolean isInTransaction() {
    return transaction != null;
  }

  Transaction transaction() {
    return transaction;
  }

  void beginTransaction() {
    transaction = new Transaction();
  }

  void endTransaction() {
    transaction = null;
    unwatchAll();
  }

  /** Keeps the oldest version if a key is watched twice. */
  void watch(final Bytes key, final long version) {
    watchedVersions.putIfAbsent(new WatchedKey(database, key), version);
  }

  void unwatchAll() {
    watchedVersions.clear();
  }

  Map<WatchedKey, Long> watchedVersions() {
    return watchedVersions;
  }

  /** Once closing, no further request of this client is executed. */
  boolean isClosing() {
    return closing;
  }

  void markClosing() {
    closing = true;
  }
}
