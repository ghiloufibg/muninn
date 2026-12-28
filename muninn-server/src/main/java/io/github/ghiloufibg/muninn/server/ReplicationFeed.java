package io.github.ghiloufibg.muninn.server;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.persistence.ChunkedBuffer;
import io.github.ghiloufibg.muninn.persistence.ReplicationPosition;
import io.github.ghiloufibg.muninn.persistence.SnapshotEncoder;
import io.github.ghiloufibg.muninn.persistence.SnapshotFile;
import io.github.ghiloufibg.muninn.protocol.Resp;
import io.github.ghiloufibg.muninn.protocol.RespEncoder;
import io.github.ghiloufibg.muninn.protocol.command.ReplicationCommand;
import io.github.ghiloufibg.muninn.store.Keyspace;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The stream of every change, which each replica receives after a snapshot. A primary writes it. A
 * replica passes it on unchanged, so that all servers agree on what an offset means, whichever of
 * them becomes the primary. Costs a primary nothing until its first replica shows up. Confined to
 * the execution thread.
 */
final class ReplicationFeed {

  private static final Logger LOG = LoggerFactory.getLogger(ReplicationFeed.class);
  private static final int NO_DATABASE = -1;
  private static final int PINGS_PER_TIMEOUT = 6;
  private static final Bytes SELECT = Bytes.of("SELECT");
  private static final List<Bytes> PING = List.of(Bytes.of("PING"));
  private static final List<Bytes> MULTI = List.of(Bytes.of("MULTI"));
  private static final List<Bytes> EXEC = List.of(Bytes.of("EXEC"));

  /** The history that the current one branched off from. Both are the same up to that point. */
  private record Ancestor(Bytes historyId, long end, int database) {}

  private static final class Replica {
    private long acknowledgedOffset;
    private long lastSeenNanos;
  }

  private final Keyspace keyspace;
  private final int backlogBytes;
  private final Duration timeout;
  private final LongSupplier nanoTime;
  private final Consumer<Runnable> deliveries;
  private final Map<Session, Replica> replicas = new LinkedHashMap<>();
  private final RespEncoder pending = new RespEncoder();

  private Bytes historyId = newHistoryId();
  private Optional<Ancestor> ancestor = Optional.empty();
  // Absent while nobody could know this history, in which case it is not kept track of.
  private ReplicationBacklog backlog;
  private boolean relaying;
  private boolean insideTransaction;
  private int selectedDatabase = NO_DATABASE;
  private long lastPingNanos;
  private long fullSyncs;
  private long partialSyncs;

  /** Deliveries run once the changes made so far are as durable as they are supposed to be. */
  ReplicationFeed(
      final Keyspace keyspace,
      final ReplicationConfig config,
      final LongSupplier nanoTime,
      final Consumer<Runnable> deliveries) {
    this.keyspace = keyspace;
    this.backlogBytes = config.backlogBytes();
    this.timeout = config.timeout();
    this.nanoTime = nanoTime;
    this.deliveries = deliveries;
  }

  /**
   * What the keyspace reflects right now, or nothing if that has no name, as in the middle of a
   * transaction.
   */
  Optional<ReplicationPosition> position() {
    return backlog == null || insideTransaction
        ? Optional.empty()
        : Optional.of(new ReplicationPosition(historyId, offset(), Math.max(selectedDatabase, 0)));
  }

  /** Continues where a restored keyspace left off. */
  void continueFrom(final ReplicationPosition position) {
    historyId = position.historyId();
    ancestor = Optional.empty();
    backlog = new ReplicationBacklog(backlogBytes, position.offset());
    pending.clear();
    selectedDatabase = position.database();
    dropAll();
  }

  /** From now on this server repeats another one's changes and makes none of its own. */
  void startRelaying() {
    relaying = true;
    // Nothing has happened since this history branched off, so the original one still applies.
    if (backlog != null && replicas.isEmpty()) {
      ancestor
          .filter(origin -> origin.end() == offset())
          .ifPresent(
              origin -> {
                historyId = origin.historyId();
                selectedDatabase = origin.database();
                ancestor = Optional.empty();
              });
    }
  }

  /**
   * From now on this server makes its own changes. They need a new history, as others may go on
   * with the old one or know more of it.
   */
  void startWriting() {
    relaying = false;
    branchInto(newHistoryId());
    selectedDatabase = NO_DATABASE;
  }

  /** Goes on under the name that the primary uses for the same data. */
  void branchInto(final Bytes newId) {
    if (backlog == null || newId.equals(historyId)) {
      return;
    }
    ancestor = Optional.of(new Ancestor(historyId, offset(), selectedDatabase));
    historyId = newId;
    // They miss nothing, and learn the new name when they reconnect.
    dropAll();
  }

  /** Called when the keyspace no longer corresponds to any position. */
  void forgetPosition() {
    historyId = newHistoryId();
    ancestor = Optional.empty();
    backlog = null;
    pending.clear();
    selectedDatabase = NO_DATABASE;
    dropAll();
  }

  void append(final int database, final List<Bytes> command) {
    if (backlog == null || relaying) {
      return;
    }
    if (command.equals(MULTI)) {
      insideTransaction = true;
    } else if (command.equals(EXEC)) {
      insideTransaction = false;
    }
    if (database != selectedDatabase) {
      pending.encodeRequest(List.of(SELECT, Bytes.of(database)));
      selectedDatabase = database;
    }
    pending.encodeRequest(command);
  }

  void flush() {
    if (pending.length() == 0) {
      return;
    }
    final byte[] commands = new byte[pending.length()];
    pending.contents().get(commands);
    pending.clear();
    send(commands);
  }

  /** Passes on changes that were just repeated here, after which a database is selected. */
  void relay(final byte[] commands, final int database) {
    flush();
    selectedDatabase = database;
    send(commands);
  }

  private void send(final byte[] commands) {
    backlog.append(commands);
    replicas
        .keySet()
        .forEach(replica -> deliveries.accept(() -> replica.replies().stream(commands)));
  }

  boolean isReplica(final Session session) {
    // Asked for every request, and most servers have no replicas.
    return !replicas.isEmpty() && replicas.containsKey(session);
  }

  /** Turns a client into a replica, sending it either what it missed or everything. */
  void attach(final Session session, final ReplicationCommand.Synchronize request) {
    if (backlog == null) {
      backlog = new ReplicationBacklog(backlogBytes, 0);
      lastPingNanos = nanoTime.getAsLong();
    }
    // Everything up to here is either in the snapshot or in what is sent from the backlog.
    flush();
    final Optional<byte[]> missed =
        sharesHistory(request) ? backlog.since(request.offset()) : Optional.empty();
    final ReplyChannel replies = session.replies();
    if (missed.isPresent()) {
      partialSyncs++;
      final Resp header = new Resp.SimpleString("CONTINUE " + historyId);
      deliveries.accept(() -> replies.reply(header));
      deliveries.accept(() -> replies.stream(missed.get()));
    } else {
      fullSyncs++;
      if (!relaying) {
        selectedDatabase = NO_DATABASE;
      }
      final ChunkedBuffer snapshot = SnapshotEncoder.encode(keyspace);
      final Resp header =
          new Resp.SimpleString(
              "FULLRESYNC "
                  + historyId
                  + " "
                  + backlog.end()
                  + " "
                  + SnapshotFile.transferSize(snapshot)
                  + (selectedDatabase > 0 ? " " + selectedDatabase : ""));
      deliveries.accept(() -> replies.reply(header));
      deliveries.accept(() -> replies.sendSnapshot(snapshot));
    }
    final Replica replica = new Replica();
    replica.lastSeenNanos = nanoTime.getAsLong();
    replicas.put(session, replica);
    LOG.info("A replica connected and gets {}", missed.isPresent() ? "what it missed" : "all data");
  }

  private boolean sharesHistory(final ReplicationCommand.Synchronize request) {
    return request.historyId().equals(historyId)
        || ancestor
            .filter(origin -> origin.historyId().equals(request.historyId()))
            .filter(origin -> request.offset() <= origin.end())
            .isPresent();
  }

  void acknowledge(final Session session, final long offset) {
    final Replica replica = replicas.get(session);
    replica.acknowledgedOffset = offset;
    replica.lastSeenNanos = nanoTime.getAsLong();
  }

  /** The position after everything appended so far. */
  long offset() {
    return backlog == null ? 0 : backlog.end() + pending.length();
  }

  int countAcknowledged(final long offset) {
    return (int)
        replicas.values().stream().filter(replica -> replica.acknowledgedOffset >= offset).count();
  }

  /** Replicas answer a ping at once, rather than with their next regular report. */
  void requestAcknowledgements() {
    if (!replicas.isEmpty() && !relaying) {
      pending.encodeRequest(PING);
    }
  }

  void detach(final Session session) {
    if (replicas.remove(session) != null) {
      LOG.info("A replica disconnected");
    }
  }

  /** Lets replicas tell a quiet primary from a dead one, and drops replicas that are dead. */
  void tick() {
    final long now = nanoTime.getAsLong();
    if (replicas.isEmpty()) {
      return;
    }
    if (!relaying && now - lastPingNanos >= timeout.toNanos() / PINGS_PER_TIMEOUT) {
      lastPingNanos = now;
      pending.encodeRequest(PING);
    }
    for (final Map.Entry<Session, Replica> entry : List.copyOf(replicas.entrySet())) {
      if (now - entry.getValue().lastSeenNanos > timeout.toNanos()) {
        LOG.warn("Disconnecting a replica that has been silent for {}", timeout);
        drop(entry.getKey());
      }
    }
  }

  Map<String, Object> describe() {
    final Map<String, Object> fields = new LinkedHashMap<>();
    fields.put("connected_slaves", replicas.size());
    final long now = nanoTime.getAsLong();
    for (final Replica replica : replicas.values()) {
      fields.put(
          "slave" + (fields.size() - 1),
          "offset="
              + replica.acknowledgedOffset
              + ",lag="
              + Duration.ofNanos(now - replica.lastSeenNanos).toSeconds());
    }
    fields.put("master_replid", historyId);
    fields.put("master_replid2", ancestor.map(origin -> origin.historyId().toString()).orElse(""));
    fields.put("master_repl_offset", offset());
    fields.put("second_repl_offset", ancestor.map(Ancestor::end).orElse(-1L));
    fields.put("repl_backlog_active", backlog == null ? 0 : 1);
    fields.put("repl_backlog_size", backlogBytes);
    fields.put("repl_backlog_histlen", backlog == null ? 0 : backlog.size());
    fields.put("sync_full", fullSyncs);
    fields.put("sync_partial_ok", partialSyncs);
    return fields;
  }

  private void dropAll() {
    List.copyOf(replicas.keySet()).forEach(this::drop);
  }

  private void drop(final Session session) {
    replicas.remove(session);
    session.replies().closeNow();
  }

  private static Bytes newHistoryId() {
    return Bytes.of(UUID.randomUUID().toString());
  }
}
