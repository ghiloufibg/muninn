package io.github.ghiloufibg.muninn.protocol.command;

import static io.github.ghiloufibg.muninn.protocol.command.CommandTable.UNLIMITED;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.core.exception.MuninnCommandException;
import io.github.ghiloufibg.muninn.protocol.ProtocolVersion;
import java.util.List;
import java.util.Optional;

final class ConnectionSyntax {

  private ConnectionSyntax() {}

  static void define(final CommandTable table) {
    table.define("PING", 0, 1, args -> new ConnectionCommand.Ping(args.stream().findFirst()));
    table.define("ECHO", 1, args -> new ConnectionCommand.Echo(args.get(0)));
    table.define(
        "AUTH",
        1,
        2,
        args ->
            new ConnectionCommand.Authenticate(
                args.size() == 1 ? Optional.empty() : Optional.of(args.getFirst()),
                args.getLast()));
    table.define("QUIT", 0, UNLIMITED, _ -> new ConnectionCommand.Quit());
    table.define(
        "SELECT",
        1,
        args ->
            new ConnectionCommand.Select(
                Arguments.integerBetween(
                    args.get(0), 0, Integer.MAX_VALUE, "DB index is out of range")));
    table.define("HELLO", 0, UNLIMITED, ConnectionSyntax::hello);
  }

  private static Command hello(final List<Bytes> args) {
    if (args.isEmpty()) {
      return new ConnectionCommand.Hello(Optional.empty(), Optional.empty(), Optional.empty());
    }
    final ProtocolVersion version =
        switch (args.getFirst().toString()) {
          case "2" -> ProtocolVersion.RESP2;
          case "3" -> ProtocolVersion.RESP3;
          default -> throw new MuninnCommandException("NOPROTO", "unsupported protocol version");
        };
    Optional<ConnectionCommand.Authenticate> credentials = Optional.empty();
    Optional<Bytes> name = Optional.empty();
    int next = 1;
    while (next < args.size()) {
      final String option = Arguments.keyword(args.get(next));
      if (option.equals("AUTH") && next + 2 < args.size()) {
        credentials =
            Optional.of(
                new ConnectionCommand.Authenticate(
                    Optional.of(args.get(next + 1)), args.get(next + 2)));
        next += 3;
      } else if (option.equals("SETNAME") && next + 1 < args.size()) {
        name = Optional.of(ClientSyntax.plainText(args.get(next + 1), "Client names"));
        next += 2;
      } else {
        throw new MuninnCommandException("Syntax error in HELLO option '" + args.get(next) + "'");
      }
    }
    return new ConnectionCommand.Hello(Optional.of(version), credentials, name);
  }
}
