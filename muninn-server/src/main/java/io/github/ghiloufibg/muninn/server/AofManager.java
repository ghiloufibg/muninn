package io.github.ghiloufibg.muninn.server;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.core.exception.MuninnCommandException;
import io.github.ghiloufibg.muninn.core.exception.MuninnPersistenceException;
import io.github.ghiloufibg.muninn.persistence.AofRewriter;
import io.github.ghiloufibg.muninn.persistence.AppendOnlyFile;
import io.github.ghiloufibg.muninn.persistence.ChunkedBuffer;
import io.github.ghiloufibg.muninn.persistence.FsyncPolicy;
import io.github.ghiloufibg.muninn.persistence.ReplicationPosition;
import io.github.ghiloufibg.muninn.store.Keyspace;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Applies the fsync policy to the append-only file and compacts it when it has grown. */
final class AofManager implements MutationLog {

  private static final Logger LOG = LoggerFactory.getLogger(AofManager.class);
  private static final long SYNC_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(1);

  /** Where background work runs, and how its results get back to the execution thread. */
  record Executors(Executor rewriting, Executor syncing, Executor executionThread) {}

  private final Keyspace keyspace;
  private final Path path;
  private final AppendOnlyFile file;
  private final Executors executors;
  private final long minimumRewriteSize;

  private FsyncPolicy policy;
  private Supplier<Optional<ReplicationPosition>> position = Optional::empty;
  private Optional<ReplicationPosition> recordedPosition = Optional.empty();
  private boolean changedSincePosition;
  private boolean writable = true;
  private boolean rewriting;
  private long rewriteNumber;
  private boolean lastRewriteSucceeded = true;
  private CompletableFuture<Void> backgroundRewrite = CompletableFuture.completedFuture(null);
  private CompletableFuture<Void> backgroundSync = CompletableFuture.completedFuture(null);
  private long lastSyncNanos = System.nanoTime();
  private long sizeAfterRewrite;

  AofManager(
      final Keyspace keyspace,
      final Path path,
      final AppendOnlyFile file,
      final ServerConfig config,
      final Executors executors) {
    this.keyspace = keyspace;
    this.path = path;
    this.file = file;
    this.policy = config.fsyncPolicy();
    this.minimumRewriteSize = config.minimumRewriteSize();
    this.executors = executors;
    this.sizeAfterRewrite = file.size();
  }

  void setPolicy(final FsyncPolicy newPolicy) {
    policy = newPolicy;
  }

  @Override
  public void append(final int database, final List<Bytes> command) {
    file.append(database, command);
    changedSincePosition = true;
  }

  @Override
  public void recordPositionsFrom(final Supplier<Optional<ReplicationPosition>> source) {
    position = source;
  }

  @Override
  public void flush() {
    if (changedSincePosition) {
      recordPosition();
    }
    if (writable) {
      tryFlush();
    }
  }

  @Override
  public void tick() {
    // It also moves without changes to the data, but not often enough to matter in between.
    recordPosition();
    if (!writable) {
      tryFlush();
    }
    if (policy == FsyncPolicy.EVERYSEC
        && backgroundSync.isDone()
        && file.unsyncedBytes() > 0
        && System.nanoTime() - lastSyncNanos >= SYNC_INTERVAL_NANOS) {
      lastSyncNanos = System.nanoTime();
      backgroundSync = CompletableFuture.runAsync(this::syncInBackground, executors.syncing());
    }
    final boolean hasDoubled = file.size() >= 2 * sizeAfterRewrite;
    if (!rewriting && lastRewriteSucceeded && hasDoubled && file.size() >= minimumRewriteSize) {
      rewrite();
    }
  }

  @Override
  public boolean isWritable() {
    return writable;
  }

  @Override
  public void rewrite() {
    if (rewriting) {
      throw new MuninnCommandException("Background append only file rewriting already in progress");
    }
    rewriting = true;
    final long number = ++rewriteNumber;
    final ChunkedBuffer content = AofRewriter.encode(keyspace, position.get());
    file.beginRewrite();
    backgroundRewrite =
        CompletableFuture.runAsync(
            () -> {
              final MuninnPersistenceException failure = write(content);
              executors.executionThread().execute(() -> finishRewrite(number, failure));
            },
            executors.rewriting());
  }

  @Override
  public void startOver() {
    // A running rewrite uses the same temporary file, and its result is worthless now.
    backgroundRewrite.join();
    rewriteNumber++;
    rewriting = false;
    final Optional<ReplicationPosition> reached = position.get();
    file.startOver(AofRewriter.encode(keyspace, reached));
    recordedPosition = reached;
    changedSincePosition = false;
    sizeAfterRewrite = file.size();
  }

  @Override
  public Map<String, Object> describe() {
    final Map<String, Object> fields = new LinkedHashMap<>();
    fields.put("aof_enabled", 1);
    fields.put("aof_rewrite_in_progress", rewriting ? 1 : 0);
    fields.put("aof_last_bgrewrite_status", lastRewriteSucceeded ? "ok" : "err");
    fields.put("aof_last_write_status", writable ? "ok" : "err");
    fields.put("aof_current_size", file.size());
    fields.put("aof_unsynced_bytes", file.unsyncedBytes());
    return fields;
  }

  @Override
  public void close() {
    backgroundRewrite.join();
    backgroundSync.join();
    if (rewriting) {
      file.abandonRewrite();
    }
    recordPosition();
    try {
      file.close();
    } catch (final MuninnPersistenceException failure) {
      LOG.error("Could not write the last commands to the append-only file", failure);
    }
  }

  private void recordPosition() {
    final Optional<ReplicationPosition> reached = position.get();
    if (changedSincePosition || !reached.equals(recordedPosition)) {
      reached.ifPresent(file::append);
      recordedPosition = reached;
      changedSincePosition = false;
    }
  }

  private void tryFlush() {
    try {
      file.flush();
      if (policy == FsyncPolicy.ALWAYS && file.unsyncedBytes() > 0) {
        file.force();
      }
      if (!writable) {
        writable = true;
        LOG.info("The append-only file is writable again");
      }
    } catch (final MuninnPersistenceException failure) {
      // Clients were promised durability, so replying now would be a lie.
      if (policy == FsyncPolicy.ALWAYS) {
        throw failure;
      }
      if (writable) {
        LOG.error("Refusing writes until the append-only file is writable again", failure);
      }
      writable = false;
    }
  }

  private void syncInBackground() {
    try {
      file.force();
    } catch (final MuninnPersistenceException failure) {
      LOG.error("Could not sync the append-only file", failure);
    }
  }

  private MuninnPersistenceException write(final ChunkedBuffer content) {
    try {
      AppendOnlyFile.writeRewrite(path, content);
      return null;
    } catch (final MuninnPersistenceException failure) {
      return failure;
    }
  }

  private void finishRewrite(final long number, final MuninnPersistenceException writeFailure) {
    if (number != rewriteNumber) {
      return;
    }
    rewriting = false;
    try {
      if (writeFailure != null) {
        file.abandonRewrite();
        throw writeFailure;
      }
      file.completeRewrite();
      sizeAfterRewrite = file.size();
      lastRewriteSucceeded = true;
      LOG.info("Rewrote the append-only file down to {} bytes", sizeAfterRewrite);
    } catch (final MuninnPersistenceException failure) {
      lastRewriteSucceeded = false;
      LOG.error("Could not rewrite the append-only file", failure);
    }
  }
}
