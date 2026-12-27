package io.github.ghiloufibg.muninn.protocol.command;

import static io.github.ghiloufibg.muninn.protocol.command.CommandTable.UNLIMITED;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.core.exception.MuninnCommandException;
import io.github.ghiloufibg.muninn.protocol.command.StringCommand.Condition;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

final class StringSyntax {

  private StringSyntax() {}

  static void define(final CommandTable table) {
    table.define(
        "GETSET",
        2,
        args ->
            new StringCommand.Set(
                args.get(0), args.get(1), Condition.ALWAYS, true, Optional.empty(), false));
    table.define("GETEX", 1, UNLIMITED, StringSyntax::getAndExpire);
    table.define(
        "MSETNX",
        2,
        UNLIMITED,
        args -> new StringCommand.MultiSetIfAbsent(entries(args, "msetnx")));
    table.define("GET", 1, args -> new StringCommand.Get(args.get(0)));
    table.define("GETDEL", 1, args -> new StringCommand.GetDel(args.get(0)));
    table.define("SET", 2, UNLIMITED, StringSyntax::set);
    table.define(
        "SETEX", 3, args -> setWithExpiry(args, ExpiryTime.ofSeconds(args.get(1), false, "setex")));
    table.define(
        "PSETEX",
        3,
        args -> setWithExpiry(args, ExpiryTime.ofMillis(args.get(1), false, "psetex")));
    table.define("SETNX", 2, args -> new StringCommand.SetIfAbsent(args.get(0), args.get(1)));
    table.define("MGET", 1, UNLIMITED, StringCommand.MultiGet::new);
    table.define("MSET", 2, UNLIMITED, args -> new StringCommand.MultiSet(entries(args, "mset")));
    table.define("APPEND", 2, args -> new StringCommand.Append(args.get(0), args.get(1)));
    table.define("STRLEN", 1, args -> new StringCommand.StrLen(args.get(0)));
    table.define(
        "GETRANGE",
        3,
        args ->
            new StringCommand.GetRange(
                args.get(0), Arguments.integer(args.get(1)), Arguments.integer(args.get(2))));
    table.define(
        "SETRANGE",
        3,
        args ->
            new StringCommand.SetRange(
                args.get(0),
                Arguments.integerBetween(
                    args.get(1), 0, Integer.MAX_VALUE, "offset is out of range"),
                args.get(2)));
    table.define("INCR", 1, args -> new StringCommand.IncrBy(args.get(0), 1));
    table.define("DECR", 1, args -> new StringCommand.IncrBy(args.get(0), -1));
    table.define(
        "INCRBY", 2, args -> new StringCommand.IncrBy(args.get(0), Arguments.integer(args.get(1))));
    table.define("DECRBY", 2, args -> new StringCommand.IncrBy(args.get(0), negated(args.get(1))));
    table.define(
        "INCRBYFLOAT",
        2,
        args -> new StringCommand.IncrByFloat(args.get(0), Arguments.decimal(args.get(1))));
  }

  private static Command set(final List<Bytes> args) {
    Condition condition = Condition.ALWAYS;
    boolean returnPrevious = false;
    boolean keepExpiry = false;
    ExpiryTime expiry = null;
    for (int i = 2; i < args.size(); i++) {
      final String option = Arguments.keyword(args.get(i));
      switch (option) {
        case "NX" -> condition = only(condition, Condition.IF_ABSENT);
        case "XX" -> condition = only(condition, Condition.IF_PRESENT);
        case "GET" -> returnPrevious = true;
        case "KEEPTTL" -> keepExpiry = true;
        case "EX", "PX", "EXAT", "PXAT" -> {
          if (expiry != null || i + 1 == args.size()) {
            throw Arguments.syntaxError();
          }
          expiry = expiry(option, args.get(++i), "set");
        }
        default -> throw Arguments.syntaxError();
      }
    }
    if (keepExpiry && expiry != null) {
      throw Arguments.syntaxError();
    }
    return new StringCommand.Set(
        args.get(0),
        args.get(1),
        condition,
        returnPrevious,
        Optional.ofNullable(expiry).map(ExpiryTime::requirePositive),
        keepExpiry);
  }

  private static Command getAndExpire(final List<Bytes> args) {
    if (args.size() == 1) {
      return new StringCommand.GetAndExpire(args.get(0), Optional.empty(), false);
    }
    final String option = Arguments.keyword(args.get(1));
    if (option.equals("PERSIST") && args.size() == 2) {
      return new StringCommand.GetAndExpire(args.get(0), Optional.empty(), true);
    }
    if (!List.of("EX", "PX", "EXAT", "PXAT").contains(option) || args.size() != 3) {
      throw Arguments.syntaxError();
    }
    final ExpiryTime expiry = expiry(option, args.get(2), "getex").requirePositive();
    return new StringCommand.GetAndExpire(args.get(0), Optional.of(expiry), false);
  }

  private static ExpiryTime expiry(
      final String option, final Bytes argument, final String command) {
    final boolean absolute = option.endsWith("AT");
    return option.startsWith("P")
        ? ExpiryTime.ofMillis(argument, absolute, command)
        : ExpiryTime.ofSeconds(argument, absolute, command);
  }

  private static Command setWithExpiry(final List<Bytes> args, final ExpiryTime expiry) {
    return new StringCommand.Set(
        args.get(0),
        args.get(2),
        Condition.ALWAYS,
        false,
        Optional.of(expiry.requirePositive()),
        false);
  }

  private static Condition only(final Condition current, final Condition requested) {
    if (current != Condition.ALWAYS && current != requested) {
      throw Arguments.syntaxError();
    }
    return requested;
  }

  private static List<StringCommand.KeyValue> entries(
      final List<Bytes> args, final String command) {
    if (args.size() % 2 != 0) {
      throw Arguments.wrongArity(command);
    }
    final List<StringCommand.KeyValue> entries = new ArrayList<>(args.size() / 2);
    for (int i = 0; i < args.size(); i += 2) {
      entries.add(new StringCommand.KeyValue(args.get(i), args.get(i + 1)));
    }
    return entries;
  }

  private static long negated(final Bytes argument) {
    final long value = Arguments.integer(argument);
    if (value == Long.MIN_VALUE) {
      throw new MuninnCommandException("decrement would overflow");
    }
    return -value;
  }
}
