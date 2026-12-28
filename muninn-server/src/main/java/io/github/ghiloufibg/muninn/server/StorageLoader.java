package io.github.ghiloufibg.muninn.server;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.core.exception.MuninnCommandException;
import io.github.ghiloufibg.muninn.core.exception.MuninnPersistenceException;
import io.github.ghiloufibg.muninn.core.exception.MuninnTypeException;
import io.github.ghiloufibg.muninn.persistence.AofReplayer;
import io.github.ghiloufibg.muninn.persistence.AofRewriter;
import io.github.ghiloufibg.muninn.persistence.AppendOnlyFile;
import io.github.ghiloufibg.muninn.persistence.ReplicationPosition;
import io.github.ghiloufibg.muninn.persistence.SnapshotFile;
import io.github.ghiloufibg.muninn.protocol.command.ChangesData;
import io.github.ghiloufibg.muninn.protocol.command.Command;
import io.github.ghiloufibg.muninn.protocol.command.CommandParser;
import io.github.ghiloufibg.muninn.protocol.command.ConnectionCommand;
import io.github.ghiloufibg.muninn.store.ExpiryMode;
import io.github.ghiloufibg.muninn.store.Keyspace;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Restores the keyspace at startup. The append-only file wins, as it is the more recent copy. */
final class StorageLoader {

  private static final Logger LOG = LoggerFactory.getLogger(StorageLoader.class);

  private final Keyspace keyspace;
  private final CommandParser parser;
  private Optional<ReplicationPosition> position = Optional.empty();

  StorageLoader(final Keyspace keyspace, final CommandParser parser) {
    this.keyspace = keyspace;
    this.parser = parser;
  }

  /** Which part of a primary's history the restored data reflects, if that is known. */
  Optional<ReplicationPosition> position() {
    return position;
  }

  void loadSnapshot(final SnapshotFile snapshot) {
    if (snapshot.exists()) {
      // Changes that a replica has missed may refer to keys that have expired in the meantime.
      keyspace.setExpiryMode(ExpiryMode.IGNORE);
      position = snapshot.load(keyspace);
      keyspace.setExpiryMode(ExpiryMode.REMOVE);
      LOG.info("Loaded snapshot {}", snapshot.path());
    }
  }

  /**
   * Replays the log and opens it for appending. When the log is first turned on, it starts out with
   * the snapshot's data. Starting it empty would lose that data at the next restart.
   */
  AppendOnlyFile openLog(final Path path, final SnapshotFile snapshot) {
    if (!Files.exists(path)) {
      loadSnapshot(snapshot);
      return AppendOnlyFile.create(path, AofRewriter.encode(keyspace, position));
    }
    final CommandDispatcher dispatcher = CommandDispatcher.forReplay(keyspace);
    final Session loader = new Session(NullReplyChannel.INSTANCE);
    keyspace.setExpiryMode(ExpiryMode.IGNORE);
    final AofReplayer.Outcome outcome =
        AofReplayer.replay(
            path, group -> group.forEach(command -> replay(dispatcher, loader, command)));
    keyspace.setExpiryMode(ExpiryMode.REMOVE);
    position = outcome.position();
    warnIfTruncated(path, outcome.validLength());
    LOG.info("Replayed append-only file {}", path);
    return AppendOnlyFile.open(path, outcome.validLength());
  }

  private void replay(
      final CommandDispatcher dispatcher, final Session loader, final List<Bytes> command) {
    try {
      final Command parsed = parser.parse(command);
      if (!(parsed instanceof ChangesData || parsed instanceof ConnectionCommand.Select)) {
        throw new MuninnCommandException("not a command that is ever logged");
      }
      dispatcher.dispatch(loader, parsed);
    } catch (final MuninnCommandException | MuninnTypeException error) {
      throw new MuninnPersistenceException(
          "the append-only file holds an invalid " + command.getFirst() + " command", error);
    }
  }

  private static void warnIfTruncated(final Path path, final long validLength) {
    try {
      final long dropped = Files.size(path) - validLength;
      if (dropped > 0) {
        LOG.warn("Dropping an incomplete command of {} bytes at the end of {}", dropped, path);
      }
    } catch (final IOException failure) {
      throw new MuninnPersistenceException("could not read " + path, failure);
    }
  }
}
