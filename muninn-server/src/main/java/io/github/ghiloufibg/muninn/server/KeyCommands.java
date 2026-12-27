package io.github.ghiloufibg.muninn.server;

import io.github.ghiloufibg.muninn.core.GlobPattern;
import io.github.ghiloufibg.muninn.core.exception.MuninnCommandException;
import io.github.ghiloufibg.muninn.protocol.Resp;
import io.github.ghiloufibg.muninn.protocol.command.KeyCommand;
import io.github.ghiloufibg.muninn.store.Db;

final class KeyCommands {

  Resp execute(final Db db, final KeyCommand command) {
    return switch (command) {
      case KeyCommand.Del del -> Resp.integer(del.keys().stream().filter(db::remove).count());
      case KeyCommand.Exists exists ->
          Resp.integer(exists.keys().stream().filter(db::contains).count());
      case KeyCommand.Type type ->
          new Resp.SimpleString(
              db.find(type.key()).map(value -> value.type().displayName()).orElse("none"));
      case KeyCommand.Keys keys ->
          Resp.bulkArray(db.keys(GlobPattern.compile(keys.pattern())::matches));
      case KeyCommand.RandomKey _ -> Resp.bulk(db.randomKey().orElse(null));
      case KeyCommand.Rename rename -> rename(db, rename);
      case KeyCommand.ObjectEncoding object ->
          db.find(object.key())
              .map(value -> Resp.bulk(value.encoding().displayName()))
              .orElse(Resp.NullReply.BULK);
    };
  }

  private static Resp rename(final Db db, final KeyCommand.Rename command) {
    if (!db.contains(command.key())) {
      throw new MuninnCommandException("no such key");
    }
    if (!command.onlyIfAbsent()) {
      db.rename(command.key(), command.newKey());
      return Resp.OK;
    }
    if (db.contains(command.newKey())) {
      return Resp.integer(0);
    }
    db.rename(command.key(), command.newKey());
    return Resp.integer(1);
  }
}
