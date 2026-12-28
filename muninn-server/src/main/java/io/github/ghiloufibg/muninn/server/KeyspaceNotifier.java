package io.github.ghiloufibg.muninn.server;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.core.exception.MuninnCommandException;
import io.github.ghiloufibg.muninn.protocol.command.BitmapCommand;
import io.github.ghiloufibg.muninn.protocol.command.Command;
import io.github.ghiloufibg.muninn.protocol.command.GeoCommand;
import io.github.ghiloufibg.muninn.protocol.command.HashCommand;
import io.github.ghiloufibg.muninn.protocol.command.HyperLogLogCommand;
import io.github.ghiloufibg.muninn.protocol.command.KeyCommand;
import io.github.ghiloufibg.muninn.protocol.command.ListCommand;
import io.github.ghiloufibg.muninn.protocol.command.SetCommand;
import io.github.ghiloufibg.muninn.protocol.command.SortedSetCommand;
import io.github.ghiloufibg.muninn.protocol.command.StreamCommand;
import io.github.ghiloufibg.muninn.protocol.command.StringCommand;
import io.github.ghiloufibg.muninn.store.ChangeListener;
import java.util.Optional;

/** Publishes changes to keys on the channels Redis uses for them, if configured to. */
final class KeyspaceNotifier implements ChangeListener {

  private static final char BY_KEY = 'K';
  private static final char BY_EVENT = 'E';
  private static final char ALL_KINDS = 'A';
  private static final String KINDS = "g$lshzxetd";

  private record Event(char kind, String name) {}

  private final PubSub pubSub;
  private String flags;
  private Command running;
  private int writesSeen;

  KeyspaceNotifier(final PubSub pubSub, final String flags) {
    this.pubSub = pubSub;
    configure(flags);
  }

  /** Takes the letters of Redis's {@code notify-keyspace-events}. */
  void configure(final String newFlags) {
    final String known = KINDS + ALL_KINDS + BY_KEY + BY_EVENT;
    if (!newFlags.chars().allMatch(flag -> known.indexOf(flag) >= 0)) {
      throw new MuninnCommandException(
          "'notify-keyspace-events' may only contain the letters " + known);
    }
    flags = newFlags;
  }

  /** Names the command behind the changes to come. If there is none, they are not published. */
  void nowRunning(final Command command) {
    running = command;
    writesSeen = 0;
  }

  @Override
  public void onChange(final int database, final Bytes key, final Change change) {
    if (change == Change.WRITTEN) {
      writesSeen++;
    }
    final boolean isRemovalByStore = change == Change.EXPIRED || change == Change.EVICTED;
    if (flags.isEmpty() || running == null && !isRemovalByStore) {
      return;
    }
    final Event event = describe(change);
    if (event == null || !includes(event.kind()) && !includes(ALL_KINDS)) {
      return;
    }
    final Bytes name = Bytes.of(event.name());
    if (includes(BY_KEY)) {
      pubSub.publish(Bytes.of("__keyspace@" + database + "__:").concat(key), name);
    }
    if (includes(BY_EVENT)) {
      pubSub.publish(Bytes.of("__keyevent@" + database + "__:").concat(name), key);
    }
  }

  private boolean includes(final char flag) {
    return flags.indexOf(flag) >= 0;
  }

  private Event describe(final Change change) {
    return switch (change) {
      case WRITTEN -> describeWrite();
      case REMOVED -> new Event('g', "del");
      // A copy brings its expiry along, but counts as a single event too.
      case EXPIRY_SET -> running instanceof KeyCommand.Copy ? null : new Event('g', "expire");
      // Overwriting a string drops its expiry too, but counts as a single event.
      case EXPIRY_CLEARED ->
          running instanceof KeyCommand.Persist || running instanceof StringCommand.GetAndExpire
              ? new Event('g', "persist")
              : null;
      case RENAMED_FROM -> new Event('g', "rename_from");
      case RENAMED_TO -> new Event('g', "rename_to");
      case EXPIRED -> new Event('x', "expired");
      case EVICTED -> new Event('e', "evicted");
    };
  }

  private Event describeWrite() {
    return switch (running) {
      case StringCommand string -> new Event('$', nameOf(string));
      case ListCommand list -> new Event('l', nameOf(list));
      case HashCommand hash -> new Event('h', nameOf(hash));
      case SetCommand set -> new Event('s', nameOf(set));
      case SortedSetCommand sortedSet -> new Event('z', nameOf(sortedSet));
      case StreamCommand stream -> nameOf(stream).map(name -> new Event('t', name)).orElse(null);
      case BitmapCommand.Combine _ -> new Event('$', "set");
      case BitmapCommand _ -> new Event('$', "setbit");
      case HyperLogLogCommand _ -> new Event('$', "pfadd");
      case GeoCommand.SearchInto into ->
          new Event('z', into.isLegacy() ? "georadiusstore" : "geosearchstore");
      case KeyCommand.Copy _ -> new Event('g', "copy_to");
      default -> null;
    };
  }

  /** Moves write two keys, and each write has its own name. */
  private boolean isFirstWrite() {
    return writesSeen == 1;
  }

  private static String nameOf(final StringCommand command) {
    return switch (command) {
      case StringCommand.Append _ -> "append";
      case StringCommand.SetRange _ -> "setrange";
      case StringCommand.IncrBy _ -> "incrby";
      case StringCommand.IncrByFloat _ -> "incrbyfloat";
      default -> "set";
    };
  }

  private String nameOf(final ListCommand command) {
    return switch (command) {
      case ListCommand.Push push -> sideOf(push.end()) + "push";
      case ListCommand.Pop pop -> sideOf(pop.end()) + "pop";
      case ListCommand.BlockingPop pop -> sideOf(pop.end()) + "pop";
      case ListCommand.Move move -> nameOf(move);
      case ListCommand.BlockingMove move -> nameOf(move.move());
      case ListCommand.Trim _ -> "ltrim";
      case ListCommand.Insert _ -> "linsert";
      case ListCommand.Remove _ -> "lrem";
      default -> "lset";
    };
  }

  private String nameOf(final ListCommand.Move move) {
    return isFirstWrite() ? sideOf(move.to()) + "push" : sideOf(move.from()) + "pop";
  }

  private static String sideOf(final ListCommand.End end) {
    return end == ListCommand.End.LEFT ? "l" : "r";
  }

  private static String nameOf(final HashCommand command) {
    return switch (command) {
      case HashCommand.Delete _ -> "hdel";
      case HashCommand.IncrBy _ -> "hincrby";
      case HashCommand.IncrByFloat _ -> "hincrbyfloat";
      default -> "hset";
    };
  }

  private String nameOf(final SetCommand command) {
    return switch (command) {
      case SetCommand.Remove _ -> "srem";
      case SetCommand.Pop _ -> "spop";
      case SetCommand.Move _ -> isFirstWrite() ? "srem" : "sadd";
      case SetCommand.CombineInto into -> "s" + nameOf(into.source().operation()) + "store";
      default -> "sadd";
    };
  }

  private static String nameOf(final SortedSetCommand command) {
    return switch (command) {
      case SortedSetCommand.IncrBy _ -> "zincr";
      case SortedSetCommand.Remove _ -> "zrem";
      case SortedSetCommand.RemoveByRank _ -> "zremrangebyrank";
      case SortedSetCommand.RemoveByScore _ -> "zremrangebyscore";
      case SortedSetCommand.RangeInto _ -> "zrangestore";
      case SortedSetCommand.CombineInto into -> "z" + nameOf(into.source().operation()) + "store";
      case SortedSetCommand.Pop pop -> pop.highest() ? "zpopmax" : "zpopmin";
      default -> "zadd";
    };
  }

  /** Reading and claiming change a group, but are not announced. */
  private Optional<String> nameOf(final StreamCommand command) {
    return Optional.ofNullable(
        switch (command) {
          case StreamCommand.Add _ -> isFirstWrite() ? "xadd" : "xtrim";
          case StreamCommand.Trim _ -> "xtrim";
          case StreamCommand.Delete _ -> "xdel";
          case StreamCommand.SetLastId _ -> "xsetid";
          case StreamCommand.CreateGroup _ -> "xgroup-create";
          case StreamCommand.MoveGroup _ -> "xgroup-setid";
          case StreamCommand.RemoveGroup _ -> "xgroup-destroy";
          case StreamCommand.CreateConsumer _ -> "xgroup-createconsumer";
          case StreamCommand.RemoveConsumer _ -> "xgroup-delconsumer";
          default -> null;
        });
  }

  private static String nameOf(final SetCommand.Operation operation) {
    return switch (operation) {
      case INTERSECTION -> "inter";
      case UNION -> "union";
      case DIFFERENCE -> "diff";
    };
  }
}
