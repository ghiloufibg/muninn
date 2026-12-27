package io.github.ghiloufibg.muninn.server;

import io.github.ghiloufibg.muninn.protocol.Resp;
import io.github.ghiloufibg.muninn.protocol.command.Command;
import io.github.ghiloufibg.muninn.protocol.command.ConnectionCommand;
import io.github.ghiloufibg.muninn.protocol.command.KeyCommand;
import io.github.ghiloufibg.muninn.protocol.command.StringCommand;
import io.github.ghiloufibg.muninn.store.Db;
import io.github.ghiloufibg.muninn.store.Keyspace;

/** Routes each command to the handler of its family. */
final class CommandDispatcher {

  private final Keyspace keyspace;
  private final KeyCommands keys = new KeyCommands();
  private final StringCommands strings = new StringCommands();

  CommandDispatcher(final Keyspace keyspace) {
    this.keyspace = keyspace;
  }

  Resp dispatch(final Session session, final Command command) {
    final Db db = keyspace.db(0);
    return switch (command) {
      case ConnectionCommand connection -> dispatchConnection(connection);
      case KeyCommand key -> keys.execute(db, key);
      case StringCommand string -> strings.execute(db, string);
    };
  }

  private static Resp dispatchConnection(final ConnectionCommand command) {
    return switch (command) {
      case ConnectionCommand.Ping ping ->
          ping.message().map(Resp::bulk).orElseGet(() -> new Resp.SimpleString("PONG"));
      case ConnectionCommand.Echo echo -> Resp.bulk(echo.message());
      case ConnectionCommand.Quit _ -> Resp.OK;
    };
  }
}
