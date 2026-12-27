package io.github.ghiloufibg.muninn.server;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.protocol.ProtocolVersion;
import io.github.ghiloufibg.muninn.protocol.command.SubscriptionCommand.Kind;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/** Per-client state, confined to the execution thread. */
final class Session {

  record WatchedKey(int database, Bytes key) {}

  private static final AtomicLong LAST_ID = new AtomicLong();

  private final ReplyChannel replies;
  private final Map<WatchedKey, Long> watchedVersions = new HashMap<>();
  private final Map<Kind, Set<Bytes>> subscriptions =
      Map.of(Kind.CHANNEL, new LinkedHashSet<>(), Kind.PATTERN, new LinkedHashSet<>());
  private final Queue<Runnable> deferredRequests = new ArrayDeque<>();
  private Transaction transaction;
  private final long id;
  private Bytes name = Bytes.EMPTY;
  private ProtocolVersion protocol = ProtocolVersion.RESP2;
  private boolean authenticated;
  private boolean closing;
  private int database;

  Session(final ReplyChannel replies) {
    this.id = LAST_ID.incrementAndGet();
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

  long id() {
    return id;
  }

  Bytes name() {
    return name;
  }

  void rename(final Bytes newName) {
    name = newName;
  }

  ProtocolVersion protocol() {
    return protocol;
  }

  void useProtocol(final ProtocolVersion version) {
    protocol = version;
  }

  boolean isAuthenticated() {
    return authenticated;
  }

  void markAuthenticated() {
    authenticated = true;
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

  Set<Bytes> subscriptions(final Kind kind) {
    return subscriptions.get(kind);
  }

  int subscriptionCount() {
    return subscriptions.values().stream().mapToInt(Set::size).sum();
  }

  /** Requests that arrived while the client was blocked, oldest first. */
  Queue<Runnable> deferredRequests() {
    return deferredRequests;
  }

  /** Once closing, no further request of this client is executed. */
  boolean isClosing() {
    return closing;
  }

  void markClosing() {
    closing = true;
  }
}
