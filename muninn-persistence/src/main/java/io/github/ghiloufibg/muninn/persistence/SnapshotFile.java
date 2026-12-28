package io.github.ghiloufibg.muninn.persistence;

import io.github.ghiloufibg.muninn.core.exception.MuninnPersistenceException;
import io.github.ghiloufibg.muninn.store.Db;
import io.github.ghiloufibg.muninn.store.Keyspace;
import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.WritableByteChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Optional;
import java.util.zip.CRC32C;

/** A snapshot on disk. */
public final class SnapshotFile {

  private static final int READ_BUFFER = 256 * 1024;

  private final Path path;

  public SnapshotFile(final Path path) {
    this.path = path;
  }

  public Path path() {
    return path;
  }

  public boolean exists() {
    return Files.exists(path);
  }

  /** Replaces the file atomically and returns once it is safely on disk. */
  public void write(final ChunkedBuffer content) {
    final Path temporary = AtomicFile.temporaryFor(path);
    try {
      try (FileChannel channel =
          FileChannel.open(
              temporary,
              StandardOpenOption.CREATE,
              StandardOpenOption.TRUNCATE_EXISTING,
              StandardOpenOption.WRITE)) {
        transfer(content, channel);
        channel.force(true);
      }
      AtomicFile.replace(temporary, path);
    } catch (final IOException failure) {
      throw new MuninnPersistenceException("could not write snapshot " + path, failure);
    }
  }

  /** The number of bytes that {@link #transfer} writes. */
  public static long transferSize(final ChunkedBuffer content) {
    return content.size() + SnapshotFormat.CHECKSUM_BYTES;
  }

  /** Writes exactly what a snapshot file consists of. */
  public static void transfer(final ChunkedBuffer content, final WritableByteChannel target)
      throws IOException {
    final CRC32C checksum = new CRC32C();
    for (final ByteBuffer chunk : content.contents()) {
      checksum.update(chunk.duplicate());
      AtomicFile.writeFully(target, chunk);
    }
    AtomicFile.writeFully(
        target,
        ByteBuffer.allocate(SnapshotFormat.CHECKSUM_BYTES)
            .putInt((int) checksum.getValue())
            .flip());
  }

  /** Replaces everything in the keyspace, unless the file is damaged. */
  public void replace(final Keyspace keyspace) {
    boolean verified = false;
    try {
      verify();
      verified = true;
      keyspace.databases().forEach(Db::clear);
      load(keyspace);
    } catch (final MuninnPersistenceException failure) {
      // Better nothing than half of it.
      if (verified) {
        keyspace.databases().forEach(Db::clear);
      }
      throw failure;
    } catch (final EOFException _) {
      throw corrupt("it ends too early");
    } catch (final IOException failure) {
      throw new MuninnPersistenceException("could not read snapshot " + path, failure);
    }
  }

  /**
   * Loads into an empty keyspace. The whole file is verified before anything is loaded. Returns the
   * replication position that the data has reached, if there is one.
   */
  public Optional<ReplicationPosition> load(final Keyspace keyspace) {
    try {
      final long bodyLength = verify();
      try (DataInputStream input = open()) {
        return new SnapshotReader(input, bodyLength, keyspace).read();
      }
    } catch (final EOFException _) {
      throw corrupt("it ends too early");
    } catch (final IOException failure) {
      throw new MuninnPersistenceException("could not read snapshot " + path, failure);
    }
  }

  private long verify() throws IOException {
    final long bodyLength = Files.size(path) - SnapshotFormat.CHECKSUM_BYTES;
    if (bodyLength <= SnapshotFormat.MAGIC.length) {
      throw corrupt("it is too short");
    }
    try (DataInputStream input = open()) {
      final CRC32C checksum = new CRC32C();
      final byte[] buffer = new byte[READ_BUFFER];
      long remaining = bodyLength;
      while (remaining > 0) {
        final int count = input.read(buffer, 0, (int) Math.min(buffer.length, remaining));
        if (count < 0) {
          throw new EOFException();
        }
        checksum.update(buffer, 0, count);
        remaining -= count;
      }
      if (input.readInt() != (int) checksum.getValue()) {
        throw corrupt("its checksum does not match");
      }
    }
    return bodyLength;
  }

  private DataInputStream open() throws IOException {
    final InputStream file = Files.newInputStream(path);
    return new DataInputStream(new BufferedInputStream(file, READ_BUFFER));
  }

  private MuninnPersistenceException corrupt(final String reason) {
    return new MuninnPersistenceException("snapshot " + path + " is corrupt: " + reason);
  }
}
