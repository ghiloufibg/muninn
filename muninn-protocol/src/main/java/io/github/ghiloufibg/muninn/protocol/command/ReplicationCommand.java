package io.github.ghiloufibg.muninn.protocol.command;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.core.Numbers;
import java.time.Duration;
import java.util.Comparator;
import java.util.Optional;

public sealed interface ReplicationCommand extends Command {

  record Address(String host, int port) {

    private static final int MAX_PORT = 65_535;

    /** Reads what {@link #toString} writes. */
    public static Optional<Address> parse(final String text) {
      final int colon = text.lastIndexOf(':');
      final long port = Numbers.parseLong(Bytes.of(text.substring(colon + 1))).orElse(0);
      return colon < 1 || port < 1 || port > MAX_PORT
          ? Optional.empty()
          : Optional.of(new Address(text.substring(0, colon), (int) port));
    }

    @Override
    public String toString() {
      return host + ":" + port;
    }
  }

  /** Follows another server, or none. */
  record ReplicaOf(Optional<Address> primary) implements ReplicationCommand, NotInTransactions {}

  /** Sent by a replica to receive every change after a position in the given history. */
  record Synchronize(Bytes historyId, long offset)
      implements ReplicationCommand, NotInTransactions {}

  /** Sent by a replica to tell how far it has come. Never answered. */
  record Acknowledge(long offset) implements ReplicationCommand, NotInTransactions {}

  /**
   * Waits until this many replicas have everything written so far, or forever without a timeout.
   * Inside a transaction it only counts them.
   */
  record Wait(int replicas, Optional<Duration> timeout) implements ReplicationCommand {}

  /**
   * How recent a server's data is. Offsets compare only within the term of one primary.
   *
   * @param term the term of the primary the data came from, or zero before there was one
   * @param offset how much of that primary's history is included, or one of the constants
   * @param fromPrimary whether this server was that primary itself
   */
  record DataPosition(long term, long offset, boolean fromPrimary)
      implements Comparable<DataPosition> {

    /** Restarted with data, but no longer knowing how recent it is. */
    public static final long UNKNOWN = -1;

    public static final long EMPTY = -2;

    public boolean hasData() {
      return offset != EMPTY;
    }

    @Override
    public int compareTo(final DataPosition other) {
      return Comparator.comparingLong(DataPosition::term)
          .thenComparingLong(DataPosition::offset)
          .thenComparing(DataPosition::fromPrimary)
          .compare(this, other);
    }
  }

  /**
   * Sent between the members of a group that elects its own primary.
   *
   * @param group describes the group, which all members must agree on
   */
  record MemberMessage(String group, Address sender, Kind kind, long term, DataPosition position)
      implements ReplicationCommand, NotInTransactions {

    public enum Kind {
      POLL,
      VOTE,
      HEARTBEAT
    }
  }
}
