package io.github.ghiloufibg.muninn.protocol.command;

import static io.github.ghiloufibg.muninn.protocol.command.CommandTable.UNLIMITED;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.core.Numbers;
import io.github.ghiloufibg.muninn.core.exception.MuninnCommandException;
import io.github.ghiloufibg.muninn.protocol.command.KeyCommand.ExpiryCondition;
import io.github.ghiloufibg.muninn.protocol.command.ReplicationCommand.Address;
import io.github.ghiloufibg.muninn.protocol.command.ReplicationCommand.MemberMessage.Kind;
import java.time.Duration;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.stream.Stream;

/** Syntax of the server, transaction, messaging and generic key commands. */
final class GeneralSyntax {

  // Keeps the deadline within the range of nanosecond clocks.
  private static final long MAX_WAIT_MILLIS = Duration.ofDays(365).toMillis();

  private static final int DEFAULT_SLOW_COMMANDS = 10;

  private GeneralSyntax() {}

  static void define(final CommandTable table) {
    ConnectionSyntax.define(table);
    ClientSyntax.define(table);
    defineServer(table);
    defineReplication(table);
    defineTransactions(table);
    definePubSub(table);
    defineKeys(table);
  }

  private static Command shutdown(final List<Bytes> args) {
    if (args.isEmpty()) {
      return new ServerCommand.Shutdown(ServerCommand.SaveMode.IF_CONFIGURED);
    }
    return switch (Arguments.keyword(args.getFirst())) {
      case "SAVE" -> new ServerCommand.Shutdown(ServerCommand.SaveMode.ALWAYS);
      case "NOSAVE" -> new ServerCommand.Shutdown(ServerCommand.SaveMode.NEVER);
      default -> throw Arguments.syntaxError();
    };
  }

  private static void definePubSub(final CommandTable table) {
    table.define(
        "SUBSCRIBE",
        1,
        UNLIMITED,
        args -> new SubscriptionCommand.Subscribe(SubscriptionCommand.Kind.CHANNEL, args));
    table.define(
        "PSUBSCRIBE",
        1,
        UNLIMITED,
        args -> new SubscriptionCommand.Subscribe(SubscriptionCommand.Kind.PATTERN, args));
    table.define(
        "UNSUBSCRIBE",
        0,
        UNLIMITED,
        args -> new SubscriptionCommand.Unsubscribe(SubscriptionCommand.Kind.CHANNEL, args));
    table.define(
        "PUNSUBSCRIBE",
        0,
        UNLIMITED,
        args -> new SubscriptionCommand.Unsubscribe(SubscriptionCommand.Kind.PATTERN, args));
    table.define("PUBLISH", 2, args -> new ServerCommand.Publish(args.get(0), args.get(1)));
  }

  private static void defineReplication(final CommandTable table) {
    table.define("WAIT", 2, GeneralSyntax::waitForReplicas);
    table.define("REPLMEMBER", 7, GeneralSyntax::memberMessage);
    table.define("REPLICAOF", 2, GeneralSyntax::replicaOf);
    table.define("SLAVEOF", 2, GeneralSyntax::replicaOf);
    table.define(
        "REPLSYNC",
        2,
        args -> new ReplicationCommand.Synchronize(args.get(0), Arguments.integer(args.get(1))));
    table.define(
        "REPLACK", 1, args -> new ReplicationCommand.Acknowledge(Arguments.integer(args.get(0))));
  }

  private static Command memberMessage(final List<Bytes> args) {
    final Address sender =
        Address.parse(args.get(1).toString()).orElseThrow(Arguments::syntaxError);
    final Kind kind =
        Stream.of(Kind.values())
            .filter(each -> each.name().equals(args.get(2).toString()))
            .findFirst()
            .orElseThrow(Arguments::syntaxError);
    return new ReplicationCommand.MemberMessage(
        args.get(0).toString(),
        sender,
        kind,
        Arguments.integer(args.get(3)),
        new ReplicationCommand.DataPosition(
            Arguments.integer(args.get(4)),
            Arguments.integer(args.get(5)),
            Arguments.integer(args.get(6)) == 1));
  }

  private static Command waitForReplicas(final List<Bytes> args) {
    final int replicas =
        Arguments.integerBetween(
            args.get(0), Integer.MIN_VALUE, Integer.MAX_VALUE, Arguments.NOT_AN_INTEGER);
    final long millis =
        Numbers.parseLong(args.get(1))
            .orElseThrow(
                () -> new MuninnCommandException("timeout is not an integer or out of range"));
    if (millis < 0) {
      throw new MuninnCommandException("timeout is negative");
    }
    return new ReplicationCommand.Wait(
        replicas,
        millis == 0
            ? Optional.empty()
            : Optional.of(Duration.ofMillis(Math.min(millis, MAX_WAIT_MILLIS))));
  }

  private static Command replicaOf(final List<Bytes> args) {
    if (Arguments.keyword(args.get(0)).equals("NO")
        && Arguments.keyword(args.get(1)).equals("ONE")) {
      return new ReplicationCommand.ReplicaOf(Optional.empty());
    }
    final int port = Arguments.integerBetween(args.get(1), 1, 65_535, "Invalid master port");
    return new ReplicationCommand.ReplicaOf(Optional.of(new Address(args.get(0).toString(), port)));
  }

  private static void defineTransactions(final CommandTable table) {
    table.define("MULTI", 0, _ -> new TransactionCommand.Multi());
    table.define("EXEC", 0, _ -> new TransactionCommand.Exec());
    table.define("DISCARD", 0, _ -> new TransactionCommand.Discard());
    table.define("WATCH", 1, UNLIMITED, TransactionCommand.Watch::new);
    table.define("UNWATCH", 0, _ -> new TransactionCommand.Unwatch());
  }

  private static void defineServer(final CommandTable table) {
    table.define("DBSIZE", 0, _ -> new ServerCommand.DbSize());
    table.define("FLUSHDB", 0, _ -> new ServerCommand.FlushDb());
    table.define("FLUSHALL", 0, _ -> new ServerCommand.FlushAll());
    table.define(
        "INFO",
        0,
        1,
        args ->
            new ServerCommand.Info(
                args.stream().findFirst().map(name -> name.toString().toLowerCase(Locale.ROOT))));
    table.define("SAVE", 0, _ -> new ServerCommand.Save(false));
    table.define("BGSAVE", 0, _ -> new ServerCommand.Save(true));
    table.define("BGREWRITEAOF", 0, _ -> new ServerCommand.RewriteLog());
    table.define("SHUTDOWN", 0, 1, GeneralSyntax::shutdown);
    table.define("LASTSAVE", 0, _ -> new ServerCommand.LastSave());
    table.define("CONFIG", 2, UNLIMITED, GeneralSyntax::config);
    table.define("SLOWLOG", 1, UNLIMITED, GeneralSyntax::slowLog);
    table.define("COMMAND", 0, UNLIMITED, _ -> new ServerCommand.DescribeCommands());
  }

  private static Command slowLog(final List<Bytes> args) {
    final String action = Arguments.keyword(args.getFirst());
    final int extra = args.size() - 1;
    return switch (action) {
      case "GET" -> {
        if (extra > 1) {
          throw new MuninnCommandException(
              "unknown subcommand or wrong number of arguments for '"
                  + args.getFirst()
                  + "'. Try SLOWLOG HELP.");
        }
        final long count =
            extra == 0 ? DEFAULT_SLOW_COMMANDS : Numbers.parseLong(args.get(1)).orElse(-2);
        if (count < -1) {
          throw new MuninnCommandException("count should be greater than or equal to -1");
        }
        yield new ServerCommand.SlowLogGet(count == -1 ? Long.MAX_VALUE : count);
      }
      case "LEN" -> {
        requireSubcommandArity(extra == 0, "slowlog|len");
        yield new ServerCommand.SlowLogLength();
      }
      case "RESET" -> {
        requireSubcommandArity(extra == 0, "slowlog|reset");
        yield new ServerCommand.SlowLogReset();
      }
      default -> throw unknownSubcommand(args.getFirst(), "SLOWLOG");
    };
  }

  private static void requireSubcommandArity(final boolean isRight, final String command) {
    if (!isRight) {
      throw Arguments.wrongArity(command);
    }
  }

  private static MuninnCommandException unknownSubcommand(
      final Bytes subcommand, final String command) {
    return new MuninnCommandException(
        "unknown subcommand '" + subcommand + "'. Try " + command + " HELP.");
  }

  private static Command config(final List<Bytes> args) {
    final String action = Arguments.keyword(args.get(0));
    if (action.equals("GET")) {
      return new ServerCommand.ConfigGet(args.subList(1, args.size()));
    }
    if (action.equals("SET") && args.size() == 3) {
      return new ServerCommand.ConfigSet(
          args.get(1).toString().toLowerCase(Locale.ROOT), args.get(2).toString());
    }
    throw new MuninnCommandException("only CONFIG GET and CONFIG SET name value are supported");
  }

  private static void defineKeys(final CommandTable table) {
    table.define("DEL", 1, UNLIMITED, KeyCommand.Del::new);
    table.define("UNLINK", 1, UNLIMITED, KeyCommand.Del::new);
    table.define("EXISTS", 1, UNLIMITED, KeyCommand.Exists::new);
    table.define("TYPE", 1, args -> new KeyCommand.Type(args.get(0)));
    table.define("KEYS", 1, args -> new KeyCommand.Keys(args.get(0)));
    table.define("SCAN", 1, UNLIMITED, args -> new KeyCommand.Scan(ScanOptions.parse(args, true)));
    table.define("RANDOMKEY", 0, _ -> new KeyCommand.RandomKey());
    table.define("RENAME", 2, args -> new KeyCommand.Rename(args.get(0), args.get(1), false));
    table.define("RENAMENX", 2, args -> new KeyCommand.Rename(args.get(0), args.get(1), true));
    table.define("EXPIRE", 2, UNLIMITED, args -> expire(args, false, "expire"));
    table.define("PEXPIRE", 2, UNLIMITED, args -> expire(args, false, "pexpire"));
    table.define("EXPIREAT", 2, UNLIMITED, args -> expire(args, true, "expireat"));
    table.define("PEXPIREAT", 2, UNLIMITED, args -> expire(args, true, "pexpireat"));
    table.define("TTL", 1, args -> new KeyCommand.TimeToLive(args.get(0), false, false));
    table.define("PTTL", 1, args -> new KeyCommand.TimeToLive(args.get(0), true, false));
    table.define("EXPIRETIME", 1, args -> new KeyCommand.TimeToLive(args.get(0), false, true));
    table.define("PEXPIRETIME", 1, args -> new KeyCommand.TimeToLive(args.get(0), true, true));
    table.define("TOUCH", 1, UNLIMITED, KeyCommand.Touch::new);
    table.define("COPY", 2, UNLIMITED, GeneralSyntax::copy);
    table.define("PERSIST", 1, args -> new KeyCommand.Persist(args.get(0)));
    table.define("OBJECT", 1, 2, GeneralSyntax::object);
    table.define("MEMORY", 1, UNLIMITED, GeneralSyntax::memory);
  }

  private static Command expire(
      final List<Bytes> args, final boolean absolute, final String command) {
    final Set<ExpiryCondition> conditions = EnumSet.noneOf(ExpiryCondition.class);
    for (final Bytes option : args.subList(2, args.size())) {
      conditions.add(
          switch (Arguments.keyword(option)) {
            case "NX" -> ExpiryCondition.NX;
            case "XX" -> ExpiryCondition.XX;
            case "GT" -> ExpiryCondition.GT;
            case "LT" -> ExpiryCondition.LT;
            default -> throw new MuninnCommandException("Unsupported option " + option);
          });
    }
    if (conditions.contains(ExpiryCondition.NX) && conditions.size() > 1) {
      throw new MuninnCommandException(
          "NX and XX, GT or LT options at the same time are not compatible");
    }
    if (conditions.contains(ExpiryCondition.GT) && conditions.contains(ExpiryCondition.LT)) {
      throw new MuninnCommandException("GT and LT options at the same time are not compatible");
    }
    final ExpiryTime time =
        command.startsWith("p")
            ? ExpiryTime.ofMillis(args.get(1), absolute, command)
            : ExpiryTime.ofSeconds(args.get(1), absolute, command);
    return new KeyCommand.Expire(args.get(0), time, conditions);
  }

  private static Command copy(final List<Bytes> args) {
    OptionalInt database = OptionalInt.empty();
    boolean replace = false;
    for (int i = 2; i < args.size(); i++) {
      final String option = Arguments.keyword(args.get(i));
      if (option.equals("REPLACE")) {
        replace = true;
      } else if (option.equals("DB") && i + 1 < args.size()) {
        database =
            OptionalInt.of(
                Arguments.integerBetween(
                    args.get(++i), 0, Integer.MAX_VALUE, "DB index is out of range"));
      } else {
        throw Arguments.syntaxError();
      }
    }
    return new KeyCommand.Copy(args.get(0), args.get(1), database, replace);
  }

  private static Command memory(final List<Bytes> args) {
    if (!Arguments.keyword(args.getFirst()).equals("USAGE")) {
      throw unknownSubcommand(args.getFirst(), "MEMORY");
    }
    requireSubcommandArity(args.size() >= 2, "memory|usage");
    // Sizes are kept up to date, so there is no need to estimate them from samples.
    final boolean isValid =
        args.size() == 2
            || args.size() == 4
                && Arguments.keyword(args.get(2)).equals("SAMPLES")
                && Arguments.integer(args.get(3)) >= 0;
    if (!isValid) {
      throw Arguments.syntaxError();
    }
    return new KeyCommand.MemoryUsage(args.get(1));
  }

  private static Command object(final List<Bytes> args) {
    if (args.size() == 2 && Arguments.keyword(args.get(0)).equals("ENCODING")) {
      return new KeyCommand.ObjectEncoding(args.get(1));
    }
    throw new MuninnCommandException("only OBJECT ENCODING is supported");
  }
}
