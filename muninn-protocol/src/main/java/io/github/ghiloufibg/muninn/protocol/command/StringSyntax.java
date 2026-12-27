package io.github.ghiloufibg.muninn.protocol.command;

import static io.github.ghiloufibg.muninn.protocol.command.CommandTable.UNLIMITED;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.core.exception.MuninnCommandException;
import io.github.ghiloufibg.muninn.protocol.command.StringCommand.Condition;
import java.util.ArrayList;
import java.util.List;

final class StringSyntax {

  private StringSyntax() {}

  static void define(final CommandTable table) {
    table.define("GET", 1, args -> new StringCommand.Get(args.get(0)));
    table.define("GETDEL", 1, args -> new StringCommand.GetDel(args.get(0)));
    table.define("SET", 2, UNLIMITED, StringSyntax::set);
    table.define("SETNX", 2, args -> new StringCommand.SetIfAbsent(args.get(0), args.get(1)));
    table.define("MGET", 1, UNLIMITED, StringCommand.MultiGet::new);
    table.define("MSET", 2, UNLIMITED, StringSyntax::multiSet);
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
    for (final Bytes option : args.subList(2, args.size())) {
      switch (Arguments.keyword(option)) {
        case "NX" -> condition = only(condition, Condition.IF_ABSENT);
        case "XX" -> condition = only(condition, Condition.IF_PRESENT);
        case "GET" -> returnPrevious = true;
        default -> throw Arguments.syntaxError();
      }
    }
    return new StringCommand.Set(args.get(0), args.get(1), condition, returnPrevious);
  }

  private static Condition only(final Condition current, final Condition requested) {
    if (current != Condition.ALWAYS && current != requested) {
      throw Arguments.syntaxError();
    }
    return requested;
  }

  private static Command multiSet(final List<Bytes> args) {
    if (args.size() % 2 != 0) {
      throw Arguments.wrongArity("mset");
    }
    final List<StringCommand.KeyValue> entries = new ArrayList<>(args.size() / 2);
    for (int i = 0; i < args.size(); i += 2) {
      entries.add(new StringCommand.KeyValue(args.get(i), args.get(i + 1)));
    }
    return new StringCommand.MultiSet(entries);
  }

  private static long negated(final Bytes argument) {
    final long value = Arguments.integer(argument);
    if (value == Long.MIN_VALUE) {
      throw new MuninnCommandException("decrement would overflow");
    }
    return -value;
  }
}
