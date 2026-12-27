package io.github.ghiloufibg.muninn.persistence;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.core.exception.MuninnPersistenceException;
import io.github.ghiloufibg.muninn.core.exception.MuninnProtocolException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;

/**
 * Feeds a log back as commands. A crash can cut the last write short, so an incomplete command or
 * transaction at the very end is skipped. Damage anywhere else is an error.
 */
public final class AofReplayer {

  private static final int READ_BUFFER = 256 * 1024;

  private final Path path;
  private final Consumer<List<List<Bytes>>> executor;

  private AofReplayer(final Path path, final Consumer<List<List<Bytes>>> executor) {
    this.path = path;
    this.executor = executor;
  }

  /** Returns the length of the part that was replayed, which is where appending may resume. */
  public static long replay(final Path path, final Consumer<List<List<Bytes>>> executor) {
    return new AofReplayer(path, executor).run();
  }

  private long run() {
    final CommandLogDecoder decoder = new CommandLogDecoder();
    try (InputStream input = Files.newInputStream(path)) {
      final byte[] buffer = new byte[READ_BUFFER];
      int count = input.read(buffer);
      while (count >= 0) {
        decoder.feed(buffer, 0, count);
        replayDecoded(decoder);
        count = input.read(buffer);
      }
      return decoder.completeBytes();
    } catch (final IOException failure) {
      throw new MuninnPersistenceException("could not read " + path, failure);
    } catch (final MuninnProtocolException damage) {
      throw new MuninnPersistenceException(
          path + " is corrupt after byte " + decoder.consumedBytes(), damage);
    }
  }

  private void replayDecoded(final CommandLogDecoder decoder) {
    Optional<List<List<Bytes>>> group = decoder.next();
    while (group.isPresent()) {
      executor.accept(group.get());
      group = decoder.next();
    }
  }
}
