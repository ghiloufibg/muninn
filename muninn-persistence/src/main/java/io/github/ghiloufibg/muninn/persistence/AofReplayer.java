package io.github.ghiloufibg.muninn.persistence;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.core.exception.MuninnPersistenceException;
import io.github.ghiloufibg.muninn.core.exception.MuninnProtocolException;
import io.github.ghiloufibg.muninn.protocol.RequestDecoder;
import io.github.ghiloufibg.muninn.protocol.RespLimits;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;

/**
 * Feeds a log back as commands. A crash can cut the last write short, so an incomplete command or
 * transaction at the very end is skipped. Damage anywhere else is an error.
 */
public final class AofReplayer {

  private static final int READ_BUFFER = 256 * 1024;
  private static final Bytes MULTI = Bytes.of("MULTI");
  private static final Bytes EXEC = Bytes.of("EXEC");

  // One client command can be logged as a larger one, so the limits for clients do not apply.
  private static final RespLimits NO_LIMITS =
      new RespLimits(64 * 1024, Integer.MAX_VALUE - 16, Integer.MAX_VALUE, 1, Long.MAX_VALUE);

  private final Path path;
  private final Consumer<List<Bytes>> executor;
  private List<List<Bytes>> transaction;
  private long validLength;

  private AofReplayer(final Path path, final Consumer<List<Bytes>> executor) {
    this.path = path;
    this.executor = executor;
  }

  /** Returns the length of the part that was replayed, which is where appending may resume. */
  public static long replay(final Path path, final Consumer<List<Bytes>> executor) {
    return new AofReplayer(path, executor).run();
  }

  private long run() {
    final RequestDecoder decoder = new RequestDecoder(NO_LIMITS);
    try (InputStream input = Files.newInputStream(path)) {
      final byte[] buffer = new byte[READ_BUFFER];
      int count = input.read(buffer);
      while (count >= 0) {
        decoder.feed(buffer, 0, count);
        replayDecoded(decoder);
        count = input.read(buffer);
      }
      return validLength;
    } catch (final IOException failure) {
      throw new MuninnPersistenceException("could not read " + path, failure);
    } catch (final MuninnProtocolException damage) {
      throw new MuninnPersistenceException(
          path + " is corrupt after byte " + decoder.consumedBytes(), damage);
    }
  }

  private void replayDecoded(final RequestDecoder decoder) {
    Optional<List<Bytes>> command = decoder.next();
    while (command.isPresent()) {
      replay(command.get());
      if (transaction == null) {
        validLength = decoder.consumedBytes();
      }
      command = decoder.next();
    }
  }

  private void replay(final List<Bytes> command) {
    if (command.equals(List.of(MULTI))) {
      transaction = new ArrayList<>();
    } else if (command.equals(List.of(EXEC)) && transaction != null) {
      transaction.forEach(executor);
      transaction = null;
    } else if (transaction != null) {
      transaction.add(command);
    } else {
      executor.accept(command);
    }
  }
}
