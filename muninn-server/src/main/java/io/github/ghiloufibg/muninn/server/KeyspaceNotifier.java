package io.github.ghiloufibg.muninn.server;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.core.exception.MuninnCommandException;
import io.github.ghiloufibg.muninn.protocol.command.Command;
import io.github.ghiloufibg.muninn.protocol.command.HashCommand;
import io.github.ghiloufibg.muninn.protocol.command.KeyCommand;
import io.github.ghiloufibg.muninn.protocol.command.ListCommand;
import io.github.ghiloufibg.muninn.protocol.command.SetCommand;
import io.github.ghiloufibg.muninn.protocol.command.SortedSetCommand;
import io.github.ghiloufibg.muninn.protocol.command.StringCommand;
import io.github.ghiloufibg.muninn.store.ChangeListener;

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
  }

  @Override
  public void onChange(final int database, final Bytes key, final Change change) {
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
      case EXPIRY_SET -> new Event('g', "expire");
      // Overwriting a string drops its expiry too, but counts as a single event.
      case EXPIRY_CLEARED ->
          running instanceof KeyCommand.Persist ? new Event('g', "persist") : null;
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
      default -> null;
    };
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

  private static String nameOf(final ListCommand command) {
    return switch (command) {
      case ListCommand.Push push -> sideOf(push.end()) + "push";
      case ListCommand.Pop pop -> sideOf(pop.end()) + "pop";
      case ListCommand.BlockingPop pop -> sideOf(pop.end()) + "pop";
      case ListCommand.Trim _ -> "ltrim";
      case ListCommand.Insert _ -> "linsert";
      case ListCommand.Remove _ -> "lrem";
      default -> "lset";
    };
  }

  private static String sideOf(final ListCommand.End end) {
    return end == ListCommand.End.LEFT ? "l" : "r";
  }

  private static String nameOf(final HashCommand command) {
    return switch (command) {
      case HashCommand.Delete _ -> "hdel";
      case HashCommand.IncrBy _ -> "hincrby";
      default -> "hset";
    };
  }

  private static String nameOf(final SetCommand command) {
    return switch (command) {
      case SetCommand.Remove _ -> "srem";
      case SetCommand.Pop _ -> "spop";
      default -> "sadd";
    };
  }

  private static String nameOf(final SortedSetCommand command) {
    return switch (command) {
      case SortedSetCommand.IncrBy _ -> "zincr";
      case SortedSetCommand.Remove _ -> "zrem";
      case SortedSetCommand.Pop pop -> pop.highest() ? "zpopmax" : "zpopmin";
      default -> "zadd";
    };
  }
}
