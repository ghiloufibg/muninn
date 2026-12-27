package io.github.ghiloufibg.muninn.server;

import io.github.ghiloufibg.muninn.protocol.Resp;
import io.github.ghiloufibg.muninn.protocol.command.ServerCommand;
import io.github.ghiloufibg.muninn.store.Db;
import io.github.ghiloufibg.muninn.store.Keyspace;

final class ServerCommands {

  private final Keyspace keyspace;
  private final ServerInfo info;

  ServerCommands(final Keyspace keyspace, final ServerInfo info) {
    this.keyspace = keyspace;
    this.info = info;
  }

  Resp execute(final Db db, final ServerCommand command) {
    return switch (command) {
      case ServerCommand.DbSize _ -> Resp.integer(db.size());
      case ServerCommand.FlushDb _ -> {
        db.clear();
        yield Resp.OK;
      }
      case ServerCommand.FlushAll _ -> {
        keyspace.databases().forEach(Db::clear);
        yield Resp.OK;
      }
      case ServerCommand.Info request -> Resp.bulk(info.render(request.section()));
      case ServerCommand.DescribeCommands _ -> Resp.array();
    };
  }
}
