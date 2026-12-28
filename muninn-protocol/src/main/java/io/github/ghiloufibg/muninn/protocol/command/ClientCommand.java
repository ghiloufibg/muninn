package io.github.ghiloufibg.muninn.protocol.command;

import io.github.ghiloufibg.muninn.core.Bytes;
import java.time.Duration;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;

/** The CLIENT commands, which look at connections and control them. */
public sealed interface ClientCommand extends Command {

  enum ClientType {
    NORMAL,
    PRIMARY,
    REPLICA,
    SUBSCRIBER
  }

  enum ReplyMode {
    ON,
    OFF,
    SKIP_NEXT
  }

  record Id() implements ClientCommand {}

  record SetName(Bytes name) implements ClientCommand {}

  record GetName() implements ClientCommand {}

  record SetLibraryName(Bytes name) implements ClientCommand {}

  record SetLibraryVersion(Bytes version) implements ClientCommand {}

  /** Describes this client. */
  record Info() implements ClientCommand {}

  /** Describes all clients, or else those that fit. */
  record ListClients(Optional<ClientType> type, Optional<Set<Long>> ids) implements ClientCommand {}

  record KillAddress(String address) implements ClientCommand {}

  /**
   * Which clients to disconnect. All conditions have to be met.
   *
   * @param minimumAgeSeconds how long a client must have been connected
   */
  record Kill(
      OptionalLong id,
      Optional<String> address,
      Optional<String> localAddress,
      Optional<ClientType> type,
      OptionalLong minimumAgeSeconds,
      boolean skipSelf)
      implements ClientCommand {}

  record Pause(Duration duration, boolean onlyWrites) implements ClientCommand {}

  record Unpause() implements ClientCommand {}

  record Reply(ReplyMode mode) implements ClientCommand {}

  /**
   * Ends the wait of another client.
   *
   * @param withError otherwise it seems to have timed out
   */
  record Unblock(long id, boolean withError) implements ClientCommand {}

  /** Has no effect, as clients are not evicted. */
  record ProtectFromEviction(boolean enabled) implements ClientCommand {}

  /** Whether the client's reads leave alone what is known about the use of keys. */
  record ReadUnnoticed(boolean enabled) implements ClientCommand {}
}
