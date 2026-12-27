package io.github.ghiloufibg.muninn.persistence;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.protocol.RequestDecoder;
import io.github.ghiloufibg.muninn.protocol.RespLimits;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/** Splits logged commands into groups that take effect together. */
public final class CommandLogDecoder {

  private static final Bytes MULTI = Bytes.of("MULTI");
  private static final Bytes EXEC = Bytes.of("EXEC");

  // One client command can be logged as a larger one, so the limits for clients do not apply.
  private static final RespLimits NO_LIMITS =
      new RespLimits(64 * 1024, Integer.MAX_VALUE - 16, Integer.MAX_VALUE, 1, Long.MAX_VALUE);

  private final RequestDecoder decoder = new RequestDecoder(NO_LIMITS);
  private List<List<Bytes>> transaction;
  private long completeBytes;

  public void feed(final byte[] data, final int offset, final int length) {
    decoder.feed(data, offset, length);
  }

  /** Returns the next command, or all commands of the next transaction, once complete. */
  public Optional<List<List<Bytes>>> next() {
    Optional<List<Bytes>> command = decoder.next();
    while (command.isPresent()) {
      final List<List<Bytes>> group = add(command.get());
      if (group != null) {
        completeBytes = decoder.consumedBytes();
        return Optional.of(group);
      }
      command = decoder.next();
    }
    return Optional.empty();
  }

  /** How much of the input the groups returned so far take up. */
  public long completeBytes() {
    return completeBytes;
  }

  long consumedBytes() {
    return decoder.consumedBytes();
  }

  private List<List<Bytes>> add(final List<Bytes> command) {
    if (command.equals(List.of(MULTI))) {
      transaction = new ArrayList<>();
      return null;
    }
    if (transaction == null) {
      return List.of(command);
    }
    if (command.equals(List.of(EXEC))) {
      final List<List<Bytes>> group = transaction;
      transaction = null;
      return group;
    }
    transaction.add(command);
    return null;
  }
}
