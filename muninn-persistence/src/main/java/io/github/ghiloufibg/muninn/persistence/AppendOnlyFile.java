package io.github.ghiloufibg.muninn.persistence;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.core.exception.MuninnPersistenceException;
import io.github.ghiloufibg.muninn.protocol.RespEncoder;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Optional;

/**
 * Log of mutating commands in request form. Commands are buffered until {@link #flush}. Confined to
 * the execution thread, except for {@link #force}, which may run in the background.
 */
public final class AppendOnlyFile implements AutoCloseable {

  private static final int NO_DATABASE = -1;
  private static final Bytes SELECT = Bytes.of("SELECT");

  /** Encoded commands plus what a reader would have taken from them for the ones that follow. */
  private static final class Output {
    private final RespEncoder encoder = new RespEncoder();
    private int database = NO_DATABASE;
    private Optional<ReplicationPosition> position = Optional.empty();

    private void append(final int targetDatabase, final List<Bytes> command) {
      if (database != targetDatabase) {
        encoder.encodeRequest(List.of(SELECT, Bytes.of(targetDatabase)));
        database = targetDatabase;
      }
      encoder.encodeRequest(command);
    }

    private void append(final ReplicationPosition reached) {
      encoder.encodeRequest(reached.toCommand(position));
      position = Optional.of(reached);
    }
  }

  private final Path path;
  private final Object channelSwap = new Object();
  private volatile FileChannel channel;
  private volatile long syncedSize;
  private Output pending = new Output();
  private Output sinceRewrite;
  private volatile long size;

  private AppendOnlyFile(final Path path, final FileChannel channel) throws IOException {
    this.path = path;
    this.channel = channel;
    this.size = channel.size();
    this.syncedSize = size;
    channel.position(size);
  }

  /** Opens a log for appending, first cutting it down to its valid length. */
  public static AppendOnlyFile open(final Path path, final long validLength) {
    try {
      final FileChannel channel = FileChannel.open(path, StandardOpenOption.WRITE);
      if (channel.size() > validLength) {
        channel.truncate(validLength);
        channel.force(true);
      }
      return new AppendOnlyFile(path, channel);
    } catch (final IOException failure) {
      throw new MuninnPersistenceException("could not open " + path, failure);
    }
  }

  /** Creates a log with the given content, replacing any existing one. */
  public static AppendOnlyFile create(final Path path, final ChunkedBuffer content) {
    writeRewrite(path, content);
    try {
      AtomicFile.replace(AtomicFile.temporaryFor(path), path);
    } catch (final IOException failure) {
      throw new MuninnPersistenceException("could not create " + path, failure);
    }
    return open(path, Long.MAX_VALUE);
  }

  public void append(final int database, final List<Bytes> command) {
    pending.append(database, command);
    if (sinceRewrite != null) {
      sinceRewrite.append(database, command);
    }
  }

  /** Notes which part of a primary's history everything appended so far amounts to. */
  public void append(final ReplicationPosition reached) {
    pending.append(reached);
    if (sinceRewrite != null) {
      sinceRewrite.append(reached);
    }
  }

  /**
   * Hands buffered commands to the operating system. After a failure they stay buffered and the
   * file is cut back to its last complete command, so that the flush can be retried.
   */
  public void flush() {
    final ByteBuffer content = pending.encoder.contents();
    if (!content.hasRemaining()) {
      return;
    }
    try {
      AtomicFile.writeFully(channel, content);
      size += content.limit();
      pending.encoder.clear();
    } catch (final IOException failure) {
      discardPartialWrite(failure);
      throw new MuninnPersistenceException("could not append to " + path, failure);
    }
  }

  /** Forces everything flushed so far to the disk. */
  public void force() {
    final FileChannel target = channel;
    final long flushed = size();
    try {
      target.force(false);
    } catch (final IOException failure) {
      // A finished rewrite closes the old channel, whose content it has already made durable.
      if (target != channel) {
        return;
      }
      throw new MuninnPersistenceException("could not sync " + path, failure);
    }
    synchronized (channelSwap) {
      if (target == channel) {
        syncedSize = Math.max(syncedSize, flushed);
      }
    }
  }

  public long size() {
    return size;
  }

  public long unsyncedBytes() {
    return Math.max(0, size - syncedSize);
  }

  /** From here on, new commands are also kept aside for the log being rewritten. */
  public void beginRewrite() {
    sinceRewrite = new Output();
  }

  /** Writes the compacted content next to the log. Safe to run in the background. */
  public static void writeRewrite(final Path path, final ChunkedBuffer content) {
    final Path temporary = AtomicFile.temporaryFor(path);
    try (FileChannel channel =
        FileChannel.open(
            temporary,
            StandardOpenOption.CREATE,
            StandardOpenOption.TRUNCATE_EXISTING,
            StandardOpenOption.WRITE)) {
      for (final ByteBuffer chunk : content.contents()) {
        AtomicFile.writeFully(channel, chunk);
      }
      channel.force(true);
    } catch (final IOException failure) {
      throw new MuninnPersistenceException("could not write " + temporary, failure);
    }
  }

  /**
   * Adds the commands logged since {@link #beginRewrite} to the compacted log and switches to it.
   * Those include everything still pending, which is durable once this returns.
   */
  public void completeRewrite() {
    final Path temporary = AtomicFile.temporaryFor(path);
    FileChannel replacement = null;
    try {
      replacement = FileChannel.open(temporary, StandardOpenOption.WRITE);
      replacement.position(replacement.size());
      AtomicFile.writeFully(replacement, sinceRewrite.encoder.contents());
      replacement.force(true);
      AtomicFile.replace(temporary, path);
      final FileChannel previous = channel;
      final long newSize = replacement.size();
      // A sync of the old file may be finishing right now and must not count for the new one.
      synchronized (channelSwap) {
        channel = replacement;
        size = newSize;
        syncedSize = newSize;
      }
      // Whatever is appended next follows these commands in the new file.
      pending = sinceRewrite;
      pending.encoder.clear();
      sinceRewrite = null;
      previous.close();
    } catch (final IOException failure) {
      if (replacement != channel) {
        closeQuietly(replacement);
        abandonRewrite();
      }
      throw new MuninnPersistenceException("could not finish rewriting " + path, failure);
    }
  }

  /** Replaces the whole log with other content, dropping whatever was still pending. */
  public void startOver(final ChunkedBuffer content) {
    beginRewrite();
    try {
      writeRewrite(path, content);
    } catch (final MuninnPersistenceException failure) {
      abandonRewrite();
      throw failure;
    }
    completeRewrite();
  }

  public void abandonRewrite() {
    sinceRewrite = null;
    try {
      Files.deleteIfExists(AtomicFile.temporaryFor(path));
    } catch (final IOException _) {
      // The next rewrite truncates a leftover file.
    }
  }

  @Override
  public void close() {
    flush();
    force();
    closeQuietly(channel);
  }

  private void discardPartialWrite(final IOException failure) {
    try {
      channel.truncate(size);
      channel.position(size);
    } catch (final IOException truncateFailure) {
      failure.addSuppressed(truncateFailure);
    }
  }

  private static void closeQuietly(final FileChannel channel) {
    try {
      if (channel != null) {
        channel.close();
      }
    } catch (final IOException _) {
      // Its content was already forced, or is being given up.
    }
  }
}
