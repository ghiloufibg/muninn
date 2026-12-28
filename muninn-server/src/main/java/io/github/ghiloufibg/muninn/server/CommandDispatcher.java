package io.github.ghiloufibg.muninn.server;

import io.github.ghiloufibg.muninn.core.exception.MuninnCommandException;
import io.github.ghiloufibg.muninn.protocol.Resp;
import io.github.ghiloufibg.muninn.protocol.command.BitmapCommand;
import io.github.ghiloufibg.muninn.protocol.command.ClientCommand;
import io.github.ghiloufibg.muninn.protocol.command.Command;
import io.github.ghiloufibg.muninn.protocol.command.ConnectionCommand;
import io.github.ghiloufibg.muninn.protocol.command.GeoCommand;
import io.github.ghiloufibg.muninn.protocol.command.HashCommand;
import io.github.ghiloufibg.muninn.protocol.command.HyperLogLogCommand;
import io.github.ghiloufibg.muninn.protocol.command.KeyCommand;
import io.github.ghiloufibg.muninn.protocol.command.ListCommand;
import io.github.ghiloufibg.muninn.protocol.command.ReplicationCommand;
import io.github.ghiloufibg.muninn.protocol.command.ServerCommand;
import io.github.ghiloufibg.muninn.protocol.command.SetCommand;
import io.github.ghiloufibg.muninn.protocol.command.SortedSetCommand;
import io.github.ghiloufibg.muninn.protocol.command.StreamCommand;
import io.github.ghiloufibg.muninn.protocol.command.StringCommand;
import io.github.ghiloufibg.muninn.protocol.command.SubscriptionCommand;
import io.github.ghiloufibg.muninn.protocol.command.TransactionCommand;
import io.github.ghiloufibg.muninn.store.Db;
import io.github.ghiloufibg.muninn.store.Keyspace;

/** Routes each command to the handler of its family. */
final class CommandDispatcher {

  private final Keyspace keyspace;
  private final ServerCommands server;
  private final ClientCommands clients;
  private final KeyCommands keys;
  private final StringCommands strings;
  private final ListCommands lists;
  private final HashCommands hashes;
  private final SetCommands sets;
  private final SortedSetCommands sortedSets;
  private final StreamCommands streams;
  private final GeoCommands places;

  CommandDispatcher(
      final ServerCommands server,
      final ClientCommands clients,
      final Keyspace keyspace,
      final Propagation propagation) {
    this.keyspace = keyspace;
    this.server = server;
    this.clients = clients;
    this.keys = new KeyCommands(keyspace, propagation);
    this.strings = new StringCommands(keyspace.clock(), propagation);
    this.lists = new ListCommands(keyspace.encodingLimits(), propagation);
    this.hashes = new HashCommands(keyspace.encodingLimits(), propagation);
    this.sets = new SetCommands(keyspace, propagation);
    this.sortedSets = new SortedSetCommands(keyspace);
    this.places = new GeoCommands(keyspace);
    this.streams = new StreamCommands(keyspace.clock(), propagation);
  }

  /** Logs hold only commands that change data, and none of those need a live server. */
  static CommandDispatcher forReplay(final Keyspace keyspace) {
    return new CommandDispatcher(
        new ServerCommands(keyspace, new ServerInfo(), null, null, null, null, null),
        null,
        keyspace,
        new Propagation());
  }

  Resp dispatch(final Session session, final Command command) {
    final Db db = keyspace.db(session.database());
    return switch (command) {
      case ConnectionCommand connection -> dispatchConnection(session, connection);
      case ServerCommand serverCommand -> server.execute(db, serverCommand);
      case TransactionCommand _, SubscriptionCommand _, ReplicationCommand _ ->
          throw new IllegalArgumentException("the engine handles session state");
      case KeyCommand key -> keys.execute(db, key);
      case StringCommand string -> strings.execute(db, string);
      case ListCommand list -> lists.execute(db, list);
      case HashCommand hash -> hashes.execute(db, hash);
      case SetCommand set -> sets.execute(db, set);
      case SortedSetCommand sortedSet -> sortedSets.execute(db, sortedSet);
      case StreamCommand stream -> streams.execute(db, stream);
      case BitmapCommand bitmap -> BitmapCommands.execute(db, bitmap);
      case HyperLogLogCommand log -> HyperLogLogCommands.execute(db, log);
      case ClientCommand client -> clients.execute(session, client);
      case GeoCommand geo -> places.execute(db, geo);
    };
  }

  private Resp dispatchConnection(final Session session, final ConnectionCommand command) {
    return switch (command) {
      case ConnectionCommand.Ping ping ->
          ping.message().map(Resp::bulk).orElseGet(() -> new Resp.SimpleString("PONG"));
      case ConnectionCommand.Echo echo -> Resp.bulk(echo.message());
      case ConnectionCommand.Select select -> {
        if (select.database() >= keyspace.databases().size()) {
          throw new MuninnCommandException("DB index is out of range");
        }
        session.selectDatabase(select.database());
        yield Resp.OK;
      }
      case ConnectionCommand.Authenticate _, ConnectionCommand.Hello _ ->
          throw new IllegalArgumentException("the engine handles session state");
      case ConnectionCommand.Quit _ -> Resp.OK;
    };
  }
}
