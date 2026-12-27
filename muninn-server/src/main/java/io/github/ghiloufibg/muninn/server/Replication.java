package io.github.ghiloufibg.muninn.server;

import io.github.ghiloufibg.muninn.core.exception.MuninnCommandException;
import io.github.ghiloufibg.muninn.core.exception.MuninnPersistenceException;
import io.github.ghiloufibg.muninn.core.exception.MuninnProtocolException;
import io.github.ghiloufibg.muninn.persistence.SnapshotFile;
import io.github.ghiloufibg.muninn.protocol.Resp;
import io.github.ghiloufibg.muninn.protocol.command.ReplicationCommand;
import io.github.ghiloufibg.muninn.protocol.command.ReplicationCommand.Address;
import io.github.ghiloufibg.muninn.store.ExpiryMode;
import io.github.ghiloufibg.muninn.store.Keyspace;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Whether this server follows a primary, and what that entails. Confined to the execution thread.
 */
final class Replication {

  private static final Logger LOG = LoggerFactory.getLogger(Replication.class);

  /** A connection to a primary that is kept up until closed. */
  interface PrimaryLink {

    Address address();

    boolean isUp();

    /** How much of the primary's history has been applied, or -1 before the first full copy. */
    long offset();

    /** Starts over with a new connection, keeping the data. Must not block. */
    void reconnect();

    /** Must not block. */
    void close();
  }

  @FunctionalInterface
  interface LinkFactory {
    PrimaryLink open(Address primary, Replication replication);
  }

  private final Keyspace keyspace;
  private final CommandExecutor executor;
  private final MutationLog mutationLog;
  private final ReplicationFeed feed;
  private final LinkFactory links;
  private Optional<PrimaryLink> link = Optional.empty();
  private Optional<Failover> failover = Optional.empty();
  private boolean replica;
  private Session primary = new Session(NullReplyChannel.INSTANCE);

  Replication(
      final Keyspace keyspace,
      final CommandExecutor executor,
      final MutationLog mutationLog,
      final ReplicationFeed feed,
      final LinkFactory links) {
    this.keyspace = keyspace;
    this.executor = executor;
    this.mutationLog = mutationLog;
    this.feed = feed;
    this.links = links;
  }

  boolean isReplica() {
    return replica;
  }

  /** Hands the decision about this server's role over to elections. */
  void manageBy(final Failover manager) {
    failover = Optional.of(manager);
  }

  /** Keeps the data, but neither changes it nor follows anyone yet. */
  void awaitPrimary() {
    close();
    link = Optional.empty();
    becomeReplica();
  }

  /** Follows a newly elected primary, even if it is the same server as before. */
  void followElected(final Address address) {
    if (link.isPresent() && link.get().address().equals(address)) {
      link.get().reconnect();
    } else {
      follow(address);
    }
  }

  private void becomeReplica() {
    replica = true;
    executor.setReadOnly(true);
    keyspace.setExpiryMode(ExpiryMode.HIDE);
  }

  Resp follow(final Address address) {
    if (link.isPresent() && link.get().address().equals(address)) {
      return new Resp.SimpleString("OK Already connected to specified master");
    }
    close();
    becomeReplica();
    link = Optional.of(links.open(address, this));
    LOG.info("Following the primary at {}", address);
    return Resp.OK;
  }

  Resp promote() {
    if (isReplica()) {
      close();
      link = Optional.empty();
      replica = false;
      executor.setReadOnly(false);
      keyspace.setExpiryMode(ExpiryMode.REMOVE);
      LOG.info("No longer following a primary, and accepting writes");
    }
    return Resp.OK;
  }

  void attach(final Session session, final ReplicationCommand.Synchronize request) {
    if (failover.isPresent() && !failover.get().isLeading()) {
      throw new MuninnCommandException("NOMASTERLINK", "this server is not the primary");
    }
    if (link.isPresent() && link.get().offset() < 0) {
      throw new MuninnCommandException(
          "NOMASTERLINK", "this server has not copied the data of its own primary yet");
    }
    feed.attach(session, request);
  }

  /** Replaces all data with the primary's. */
  void load(final PrimaryLink source, final SnapshotFile snapshot, final String historyId) {
    requireCurrent(source);
    if (historyId.equals(feed.historyId().toString())) {
      throw new MuninnCommandException("a server cannot follow itself");
    }
    // Keys that have expired since the snapshot was taken wait for the primary to remove them.
    keyspace.setExpiryMode(ExpiryMode.IGNORE);
    try {
      executor.withoutEvents(() -> snapshot.replace(keyspace));
    } catch (final MuninnPersistenceException failure) {
      if (keyspace.databases().stream().allMatch(db -> db.size() == 0)) {
        failover.ifPresent(Failover::lostData);
      }
      throw failure;
    } finally {
      keyspace.setExpiryMode(ExpiryMode.HIDE);
      feed.startNewHistory();
    }
    mutationLog.startOver();
    primary = new Session(NullReplyChannel.INSTANCE);
  }

  /** From now on every change arrives, on top of data that is complete. */
  void inSync(final PrimaryLink source) {
    requireCurrent(source);
    failover.ifPresent(manager -> manager.inSyncWith(source.address()));
  }

  long linkOffset() {
    return link.map(PrimaryLink::offset).orElse(-1L);
  }

  /** Repeats what the primary did. Commands in one group take effect together. */
  void apply(final PrimaryLink source, final List<List<CommandEngine.Request>> groups) {
    requireCurrent(source);
    keyspace.setExpiryMode(ExpiryMode.IGNORE);
    try {
      groups.forEach(group -> keyspace.atOneInstant(() -> executor.repeat(primary, group)));
    } finally {
      keyspace.setExpiryMode(ExpiryMode.HIDE);
    }
  }

  void close() {
    link.ifPresent(PrimaryLink::close);
  }

  Map<String, Object> describe() {
    final Map<String, Object> fields = new LinkedHashMap<>();
    fields.put("role", isReplica() ? "slave" : "master");
    if (replica && link.isEmpty()) {
      fields.put("master_link_status", "down");
    }
    link.ifPresent(
        current -> {
          fields.put("master_host", current.address().host());
          fields.put("master_port", current.address().port());
          fields.put("master_link_status", current.isUp() ? "up" : "down");
          fields.put("slave_repl_offset", current.offset());
          fields.put("slave_read_only", 1);
        });
    failover.ifPresent(manager -> fields.putAll(manager.describe()));
    fields.putAll(feed.describe());
    return fields;
  }

  private void requireCurrent(final PrimaryLink source) {
    if (link.isEmpty() || link.get() != source) {
      throw new MuninnProtocolException("no longer following this primary");
    }
  }
}
