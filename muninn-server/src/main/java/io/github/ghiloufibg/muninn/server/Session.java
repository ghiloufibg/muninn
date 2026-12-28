package io.github.ghiloufibg.muninn.server;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.protocol.ProtocolVersion;
import io.github.ghiloufibg.muninn.protocol.command.ClientCommand.ReplyMode;
import io.github.ghiloufibg.muninn.protocol.command.SubscriptionCommand.Kind;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/** Per-client state, confined to the execution thread. */
final class Session {

  record WatchedKey(int database, Bytes key) {}

  private static final int MAX_SUBCOMMAND_BYTES = 32;
  private static final Set<String> WITH_SUBCOMMANDS =
      Set.of("client", "config", "memory", "object", "slowlog", "xgroup", "xinfo");
  private static final AtomicLong LAST_ID = new AtomicLong();

  private final ReplyChannel replies;
  private final Map<WatchedKey, Long> watchedVersions = new HashMap<>();
  private final Map<Kind, Set<Bytes>> subscriptions =
      Map.of(Kind.CHANNEL, new LinkedHashSet<>(), Kind.PATTERN, new LinkedHashSet<>());
  private final Queue<Runnable> deferredRequests = new ArrayDeque<>();
  private Transaction transaction;
  private final long id;
  private final String address;
  private final String localAddress;
  private Bytes name = Bytes.EMPTY;
  private Bytes libraryName = Bytes.EMPTY;
  private Bytes libraryVersion = Bytes.EMPTY;
  private long connectedAt;
  private long lastActiveAt;
  private Bytes lastCommand = Bytes.of("NULL");
  private Bytes lastSubcommand = Bytes.EMPTY;
  private ReplyMode replyMode = ReplyMode.ON;
  private int repliesToSkip;
  private boolean closingAfterThisRequest;
  private boolean protectedFromEviction;
  private boolean readingUnnoticed;
  private ProtocolVersion protocol = ProtocolVersion.RESP2;
  private boolean authenticated;
  private boolean closing;
  private int database;

  /** For a client that is not connected through a socket. */
  Session(final ReplyChannel replies) {
    this(replies, "", "");
  }

  Session(final ReplyChannel replies, final String address, final String localAddress) {
    this.address = address;
    this.localAddress = localAddress;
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

  String address() {
    return address;
  }

  String localAddress() {
    return localAddress;
  }

  /** In epoch milliseconds, as are the other times. */
  long connectedAt() {
    return connectedAt;
  }

  void connected(final long epochMillis) {
    connectedAt = epochMillis;
    lastActiveAt = epochMillis;
  }

  long lastActiveAt() {
    return lastActiveAt;
  }

  void requested(final List<Bytes> arguments, final long epochMillis) {
    lastActiveAt = epochMillis;
    // Holding on to the other arguments could take up a lot of memory.
    lastCommand = arguments.getFirst();
    lastSubcommand =
        arguments.size() > 1 && arguments.get(1).length() <= MAX_SUBCOMMAND_BYTES
            ? arguments.get(1)
            : Bytes.EMPTY;
  }

  /** Its name, with that of the subcommand if there is one. */
  String lastCommand() {
    final String command = lastCommand.toString().toLowerCase(Locale.ROOT);
    return WITH_SUBCOMMANDS.contains(command)
        ? command + "|" + lastSubcommand.toString().toLowerCase(Locale.ROOT)
        : command;
  }

  Bytes libraryName() {
    return libraryName;
  }

  void setLibraryName(final Bytes newName) {
    libraryName = newName;
  }

  Bytes libraryVersion() {
    return libraryVersion;
  }

  void setLibraryVersion(final Bytes version) {
    libraryVersion = version;
  }

  void setReplyMode(final ReplyMode mode) {
    if (mode != ReplyMode.SKIP_NEXT) {
      replyMode = mode;
      repliesToSkip = 0;
    } else {
      // The reply to the command that asks for it is left out, too.
      repliesToSkip = 2;
    }
  }

  /** Decides about the next reply, and counts it. */
  boolean takesNextReply() {
    if (repliesToSkip > 0) {
      repliesToSkip--;
      return false;
    }
    return replyMode == ReplyMode.ON;
  }

  boolean isClosingAfterThisRequest() {
    return closingAfterThisRequest;
  }

  void closeAfterThisRequest() {
    closingAfterThisRequest = true;
  }

  boolean isProtectedFromEviction() {
    return protectedFromEviction;
  }

  void protectFromEviction(final boolean enabled) {
    protectedFromEviction = enabled;
  }

  boolean isReadingUnnoticed() {
    return readingUnnoticed;
  }

  void readUnnoticed(final boolean enabled) {
    readingUnnoticed = enabled;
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
