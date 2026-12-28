package io.github.ghiloufibg.muninn.server;

import io.github.ghiloufibg.muninn.core.exception.MuninnCommandException;
import io.github.ghiloufibg.muninn.core.exception.MuninnPersistenceException;
import io.github.ghiloufibg.muninn.persistence.ChunkedBuffer;
import io.github.ghiloufibg.muninn.persistence.ReplicationPosition;
import io.github.ghiloufibg.muninn.persistence.SnapshotEncoder;
import io.github.ghiloufibg.muninn.persistence.SnapshotFile;
import io.github.ghiloufibg.muninn.protocol.command.ServerCommand;
import io.github.ghiloufibg.muninn.store.Keyspace;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Decides when to snapshot and keeps track of the result. State is confined to the execution
 * thread; only file writing happens on the background executor.
 */
final class SnapshotManager {

  private static final Logger LOG = LoggerFactory.getLogger(SnapshotManager.class);
  private static final long RETRY_DELAY_MILLIS = 5_000;

  private final Keyspace keyspace;
  private final SnapshotFile file;
  private final SavePoints savePoints;
  private final Executor background;
  private final Executor executionThread;

  /** What was saved, to be remembered once that has succeeded. */
  private record Capture(
      ChunkedBuffer content, long mutations, Optional<ReplicationPosition> position) {}

  private Supplier<Optional<ReplicationPosition>> position = Optional::empty;
  private Optional<ReplicationPosition> savedPosition = Optional.empty();
  private CompletableFuture<Void> backgroundSave = CompletableFuture.completedFuture(null);
  private boolean saving;
  private boolean lastSaveSucceeded = true;
  private long lastSaveMillis;
  private long lastAttemptMillis;
  private long savedMutations;
  private Duration lastPause = Duration.ZERO;

  SnapshotManager(
      final Keyspace keyspace,
      final SnapshotFile file,
      final SavePoints savePoints,
      final Executor background,
      final Executor executionThread) {
    this.keyspace = keyspace;
    this.file = file;
    this.savePoints = savePoints;
    this.background = background;
    this.executionThread = executionThread;
    this.lastSaveMillis = keyspace.clock().millis();
    this.savedMutations = keyspace.mutations();
  }

  /** Lets snapshots say which part of a primary's history they amount to. */
  void recordPositionsFrom(final Supplier<Optional<ReplicationPosition>> source) {
    position = source;
  }

  /** Blocks every client until the snapshot is on disk. */
  void saveNow() {
    if (saving) {
      throw alreadySaving();
    }
    final Capture capture = capture();
    try {
      file.write(capture.content());
      finish(capture, null);
    } catch (final MuninnPersistenceException failure) {
      finish(capture, failure);
      throw failure;
    }
  }

  void saveInBackground() {
    if (saving) {
      throw alreadySaving();
    }
    saving = true;
    final Capture capture = capture();
    backgroundSave =
        CompletableFuture.runAsync(
            () -> {
              final MuninnPersistenceException failure = write(capture.content());
              executionThread.execute(() -> finish(capture, failure));
            },
            background);
  }

  void tick() {
    final long now = keyspace.clock().millis();
    final boolean retryAllowed = lastSaveSucceeded || now - lastAttemptMillis >= RETRY_DELAY_MILLIS;
    if (!saving
        && retryAllowed
        && savePoints.isDue((now - lastSaveMillis) / 1_000, unsavedMutations())) {
      saveInBackground();
    }
  }

  /** Saves for the last time. Throws if that fails, so that the shutdown can be called off. */
  void saveBeforeShutdown(final ServerCommand.SaveMode mode) {
    final boolean wanted =
        switch (mode) {
          case NEVER -> false;
          case ALWAYS -> true;
          case IF_CONFIGURED -> savePoints.isEnabled() && hasUnsaved();
        };
    // A running save shares the temporary file, so it has to finish first.
    backgroundSave.join();
    saving = false;
    if (wanted) {
      saveNow();
    }
  }

  long lastSaveSeconds() {
    return lastSaveMillis / 1_000;
  }

  Map<String, Object> describe() {
    final Map<String, Object> fields = new LinkedHashMap<>();
    fields.put("rdb_changes_since_last_save", unsavedMutations());
    fields.put("rdb_bgsave_in_progress", saving ? 1 : 0);
    fields.put("rdb_last_save_time", lastSaveSeconds());
    fields.put("rdb_last_bgsave_status", lastSaveSucceeded ? "ok" : "err");
    fields.put("rdb_last_pause_ms", lastPause.toMillis());
    return fields;
  }

  /** A primary restarting with an outdated position would have to copy everything to replicas. */
  private boolean hasUnsaved() {
    return unsavedMutations() > 0 || !position.get().equals(savedPosition);
  }

  private Capture capture() {
    lastAttemptMillis = keyspace.clock().millis();
    final long start = System.nanoTime();
    final Optional<ReplicationPosition> reached = position.get();
    final ChunkedBuffer content = SnapshotEncoder.encode(keyspace, reached);
    lastPause = Duration.ofNanos(System.nanoTime() - start);
    return new Capture(content, keyspace.mutations(), reached);
  }

  private MuninnPersistenceException write(final ChunkedBuffer content) {
    try {
      file.write(content);
      return null;
    } catch (final MuninnPersistenceException failure) {
      return failure;
    }
  }

  private void finish(final Capture capture, final MuninnPersistenceException failure) {
    saving = false;
    lastSaveSucceeded = failure == null;
    if (failure != null) {
      LOG.error("Snapshot failed", failure);
      return;
    }
    savedMutations = capture.mutations();
    savedPosition = capture.position();
    lastSaveMillis = keyspace.clock().millis();
    LOG.info("Snapshot saved to {}", file.path());
  }

  private long unsavedMutations() {
    return keyspace.mutations() - savedMutations;
  }

  private static MuninnCommandException alreadySaving() {
    return new MuninnCommandException("Background save already in progress");
  }
}
