package io.github.ghiloufibg.muninn.persistence;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.core.exception.MuninnPersistenceException;
import java.util.List;
import java.util.Optional;

/**
 * Which part of a primary's history some data reflects. Stored together with that data, so that a
 * restarted server can continue from there.
 *
 * @param historyId names the stream of changes, which may pass through several servers
 * @param offset how many bytes of that stream have been applied
 * @param database the database that the next command in the stream refers to
 */
public record ReplicationPosition(Bytes historyId, long offset, int database) {

  private static final Bytes NAME = Bytes.of("REPLPOS");
  private static final int SHORT_FORM = 2;
  private static final int FULL_FORM = 4;

  /** Describes this position in a log, briefly if it only moved since the previous one. */
  List<Bytes> toCommand(final Optional<ReplicationPosition> previous) {
    final boolean onlyMoved =
        previous
            .filter(last -> last.historyId.equals(historyId) && last.database == database)
            .isPresent();
    return onlyMoved
        ? List.of(NAME, Bytes.of(offset))
        : List.of(NAME, Bytes.of(offset), historyId, Bytes.of(database));
  }

  static boolean isPosition(final List<Bytes> command) {
    return command.getFirst().equals(NAME);
  }

  static ReplicationPosition fromCommand(
      final List<Bytes> command, final Optional<ReplicationPosition> previous) {
    try {
      final long offset = Long.parseLong(command.get(1).toString());
      if (command.size() == FULL_FORM) {
        return new ReplicationPosition(
            command.get(2), offset, Integer.parseInt(command.get(3).toString()));
      }
      if (command.size() == SHORT_FORM && previous.isPresent()) {
        return new ReplicationPosition(previous.get().historyId, offset, previous.get().database);
      }
    } catch (final NumberFormatException | IndexOutOfBoundsException _) {
      // Reported below.
    }
    throw new MuninnPersistenceException("invalid replication position " + command);
  }
}
