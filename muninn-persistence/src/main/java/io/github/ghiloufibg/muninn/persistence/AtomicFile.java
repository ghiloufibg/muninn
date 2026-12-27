package io.github.ghiloufibg.muninn.persistence;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.WritableByteChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;

/** File replacement that leaves either the old or the new content after a crash, never a mix. */
final class AtomicFile {

  private AtomicFile() {}

  static Path temporaryFor(final Path target) {
    return target.resolveSibling(target.getFileName() + ".tmp");
  }

  /** The source must already be forced to disk. */
  static void replace(final Path source, final Path target) throws IOException {
    Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    // The rename itself lives in the directory, which has to reach the disk as well.
    try (FileChannel directory =
        FileChannel.open(target.toAbsolutePath().getParent(), StandardOpenOption.READ)) {
      directory.force(true);
    }
  }

  static void writeFully(final WritableByteChannel channel, final ByteBuffer buffer)
      throws IOException {
    while (buffer.hasRemaining()) {
      channel.write(buffer);
    }
  }
}
