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

  /**
   * @param validLength the length of the part that was replayed, where appending may resume
   * @param position absent if anything changed after it was last recorded
   */
  public record Outcome(long validLength, Optional<ReplicationPosition> position) {}

  private final Path path;
  private final Consumer<List<List<Bytes>>> executor;
  private Optional<ReplicationPosition> lastPosition = Optional.empty();
  private boolean changedSince;

  private AofReplayer(final Path path, final Consumer<List<List<Bytes>>> executor) {
    this.path = path;
    this.executor = executor;
  }

  public static Outcome replay(final Path path, final Consumer<List<List<Bytes>>> executor) {
    return new AofReplayer(path, executor).run();
  }

  private Outcome run() {
    final CommandLogDecoder decoder = new CommandLogDecoder();
    try (InputStream input = Files.newInputStream(path)) {
      final byte[] buffer = new byte[READ_BUFFER];
      int count = input.read(buffer);
      while (count >= 0) {
        decoder.feed(buffer, 0, count);
        replayDecoded(decoder);
        count = input.read(buffer);
      }
      return new Outcome(decoder.completeBytes(), changedSince ? Optional.empty() : lastPosition);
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
      replay(group.get());
      group = decoder.next();
    }
  }

  private void replay(final List<List<Bytes>> group) {
    if (group.size() == 1 && ReplicationPosition.isPosition(group.getFirst())) {
      lastPosition = Optional.of(ReplicationPosition.fromCommand(group.getFirst(), lastPosition));
      changedSince = false;
    } else {
      executor.accept(group);
      changedSince = true;
    }
  }
}
