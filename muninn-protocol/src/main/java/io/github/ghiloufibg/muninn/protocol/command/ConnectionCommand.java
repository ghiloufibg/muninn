package io.github.ghiloufibg.muninn.protocol.command;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.protocol.ProtocolVersion;
import java.util.Optional;

public sealed interface ConnectionCommand extends Command {

  record Ping(Optional<Bytes> message) implements ConnectionCommand {}

  record Echo(Bytes message) implements ConnectionCommand {}

  record Select(int database) implements ConnectionCommand {}

  record Authenticate(Optional<Bytes> username, Bytes password)
      implements ConnectionCommand, NotInTransactions {}

  /** Without a version, only describes the connection. */
  record Hello(
      Optional<ProtocolVersion> version,
      Optional<Authenticate> credentials,
      Optional<Bytes> clientName)
      implements ConnectionCommand, NotInTransactions {}

  record Quit() implements ConnectionCommand {}
}
