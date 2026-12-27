package io.github.ghiloufibg.muninn.server;

import io.github.ghiloufibg.muninn.protocol.Resp;
import io.github.ghiloufibg.muninn.protocol.command.StringCommand;
import io.github.ghiloufibg.muninn.store.Db;
import io.github.ghiloufibg.muninn.store.RString;

final class StringCommands {

  Resp execute(final Db db, final StringCommand command) {
    return switch (command) {
      case StringCommand.Get get ->
          Resp.bulk(db.find(get.key(), RString.class).map(RString::bytes).orElse(null));
      case StringCommand.Set set -> {
        db.put(set.key(), RString.of(set.value()));
        yield Resp.OK;
      }
    };
  }
}
