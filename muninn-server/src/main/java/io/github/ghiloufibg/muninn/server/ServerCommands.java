package io.github.ghiloufibg.muninn.server;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.protocol.Resp;
import io.github.ghiloufibg.muninn.protocol.command.ServerCommand;
import io.github.ghiloufibg.muninn.store.Db;
import io.github.ghiloufibg.muninn.store.Keyspace;
import java.util.stream.Stream;

final class ServerCommands {

  private final Keyspace keyspace;
  private final ServerInfo info;
  private final ConfigRegistry config;
  private final SnapshotManager snapshots;
  private final MutationLog mutationLog;
  private final PubSub pubSub;

  ServerCommands(
      final Keyspace keyspace,
      final ServerInfo info,
      final ConfigRegistry config,
      final SnapshotManager snapshots,
      final MutationLog mutationLog,
      final PubSub pubSub) {
    this.pubSub = pubSub;
    this.mutationLog = mutationLog;
    this.snapshots = snapshots;
    this.config = config;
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
      case ServerCommand.Info request ->
          new Resp.TextReply(Bytes.of(info.render(request.section())));
      case ServerCommand.ConfigGet get ->
          new Resp.MapReply(
              config.matching(get.patterns()).entrySet().stream()
                  .flatMap(e -> Stream.of(Resp.bulk(e.getKey()), Resp.bulk(e.getValue())))
                  .toList());
      case ServerCommand.ConfigSet set -> {
        config.update(set.name(), set.value());
        yield Resp.OK;
      }
      case ServerCommand.Save save -> save(save.inBackground());
      case ServerCommand.RewriteLog _ -> {
        mutationLog.rewrite();
        yield new Resp.SimpleString("Background append only file rewriting started");
      }
      case ServerCommand.Publish publish ->
          Resp.integer(pubSub.publish(publish.channel(), publish.message()));
      case ServerCommand.Shutdown shutdown -> {
        snapshots.saveBeforeShutdown(shutdown.saveMode());
        yield Resp.OK;
      }
      case ServerCommand.LastSave _ -> Resp.integer(snapshots.lastSaveSeconds());
      case ServerCommand.DescribeCommands _ -> Resp.array();
    };
  }

  private Resp save(final boolean inBackground) {
    if (inBackground) {
      snapshots.saveInBackground();
      return new Resp.SimpleString("Background saving started");
    }
    snapshots.saveNow();
    return Resp.OK;
  }
}
