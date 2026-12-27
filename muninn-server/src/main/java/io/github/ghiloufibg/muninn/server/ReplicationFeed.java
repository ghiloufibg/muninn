package io.github.ghiloufibg.muninn.server;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.persistence.ChunkedBuffer;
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
 * The primary's side of replication: a stream of every change, which each replica receives after a
 * snapshot. Costs nothing until the first replica shows up. Confined to the execution thread.
 */
final class ReplicationFeed {

  private static final Logger LOG = LoggerFactory.getLogger(ReplicationFeed.class);
  private static final int NO_DATABASE = -1;
  private static final int PINGS_PER_TIMEOUT = 6;
  private static final Bytes SELECT = Bytes.of("SELECT");
  private static final List<Bytes> PING = List.of(Bytes.of("PING"));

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
  private ReplicationBacklog backlog;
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

  Bytes historyId() {
    return historyId;
  }

  void append(final int database, final List<Bytes> command) {
    if (backlog == null) {
      return;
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
      backlog = new ReplicationBacklog(backlogBytes);
      lastPingNanos = nanoTime.getAsLong();
    }
    // Everything up to here is either in the snapshot or in what is sent from the backlog.
    flush();
    final Optional<byte[]> missed =
        request.historyId().equals(historyId) ? backlog.since(request.offset()) : Optional.empty();
    final ReplyChannel replies = session.replies();
    if (missed.isPresent()) {
      partialSyncs++;
      deliveries.accept(() -> replies.reply(new Resp.SimpleString("CONTINUE")));
      deliveries.accept(() -> replies.stream(missed.get()));
    } else {
      fullSyncs++;
      final ChunkedBuffer snapshot = SnapshotEncoder.encode(keyspace);
      final Resp header =
          new Resp.SimpleString(
              "FULLRESYNC "
                  + historyId
                  + " "
                  + backlog.end()
                  + " "
                  + SnapshotFile.transferSize(snapshot));
      deliveries.accept(() -> replies.reply(header));
      deliveries.accept(() -> replies.sendSnapshot(snapshot));
      selectedDatabase = NO_DATABASE;
    }
    final Replica replica = new Replica();
    replica.lastSeenNanos = nanoTime.getAsLong();
    replicas.put(session, replica);
    LOG.info("A replica connected and gets {}", missed.isPresent() ? "what it missed" : "all data");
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
    if (!replicas.isEmpty()) {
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
    if (now - lastPingNanos >= timeout.toNanos() / PINGS_PER_TIMEOUT) {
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

  /** Forgets the past after the data was replaced, so that every replica starts over. */
  void startNewHistory() {
    historyId = newHistoryId();
    backlog = null;
    pending.clear();
    selectedDatabase = NO_DATABASE;
    List.copyOf(replicas.keySet()).forEach(this::drop);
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
    fields.put("master_repl_offset", offset());
    fields.put("repl_backlog_active", backlog == null ? 0 : 1);
    fields.put("repl_backlog_size", backlogBytes);
    fields.put("repl_backlog_histlen", backlog == null ? 0 : backlog.size());
    fields.put("sync_full", fullSyncs);
    fields.put("sync_partial_ok", partialSyncs);
    return fields;
  }

  private void drop(final Session session) {
    replicas.remove(session);
    session.replies().closeNow();
  }

  private static Bytes newHistoryId() {
    return Bytes.of(UUID.randomUUID().toString());
  }
}
