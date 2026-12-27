package io.github.ghiloufibg.muninn.protocol.command;

import io.github.ghiloufibg.muninn.core.Bytes;
import java.util.Optional;

public sealed interface ReplicationCommand extends Command, NotInTransactions {

  record Address(String host, int port) {

    @Override
    public String toString() {
      return host + ":" + port;
    }
  }

  /** Follows another server, or none. */
  record ReplicaOf(Optional<Address> primary) implements ReplicationCommand {}

  /** Sent by a replica to receive every change after a position in the given history. */
  record Synchronize(Bytes historyId, long offset) implements ReplicationCommand {}

  /** Sent by a replica to tell how far it has come. Never answered. */
  record Acknowledge(long offset) implements ReplicationCommand {}
}
