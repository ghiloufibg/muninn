package io.github.ghiloufibg.muninn.protocol.command;

import static io.github.ghiloufibg.muninn.protocol.command.Arguments.integer;
import static io.github.ghiloufibg.muninn.protocol.command.CommandTable.UNLIMITED;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.core.Numbers;
import io.github.ghiloufibg.muninn.core.exception.MuninnCommandException;
import io.github.ghiloufibg.muninn.protocol.command.ListCommand.End;
import java.util.List;
import java.util.OptionalLong;

final class ListSyntax {

  private ListSyntax() {}

  static void define(final CommandTable table) {
    table.define("LMOVE", 4, ListSyntax::move);
    table.define(
        "RPOPLPUSH",
        2,
        args -> new ListCommand.Move(args.get(0), args.get(1), End.RIGHT, End.LEFT));
    table.define(
        "BLMOVE",
        5,
        args -> new ListCommand.BlockingMove(move(args), Arguments.timeout(args.get(4))));
    table.define(
        "BRPOPLPUSH",
        3,
        args ->
            new ListCommand.BlockingMove(
                new ListCommand.Move(args.get(0), args.get(1), End.RIGHT, End.LEFT),
                Arguments.timeout(args.get(2))));
    table.define("LPOS", 2, UNLIMITED, ListSyntax::position);
    table.define("LPUSH", 2, UNLIMITED, args -> push(args, End.LEFT, false));
    table.define("RPUSH", 2, UNLIMITED, args -> push(args, End.RIGHT, false));
    table.define("LPUSHX", 2, UNLIMITED, args -> push(args, End.LEFT, true));
    table.define("RPUSHX", 2, UNLIMITED, args -> push(args, End.RIGHT, true));
    table.define("LPOP", 1, 2, args -> pop(args, End.LEFT));
    table.define("RPOP", 1, 2, args -> pop(args, End.RIGHT));
    table.define("BLPOP", 2, UNLIMITED, args -> blockingPop(args, End.LEFT));
    table.define("BRPOP", 2, UNLIMITED, args -> blockingPop(args, End.RIGHT));
    table.define("LLEN", 1, args -> new ListCommand.Length(args.get(0)));
    table.define("LINDEX", 2, args -> new ListCommand.Index(args.get(0), integer(args.get(1))));
    table.define(
        "LSET",
        3,
        args -> new ListCommand.SetIndex(args.get(0), integer(args.get(1)), args.get(2)));
    table.define(
        "LRANGE",
        3,
        args -> new ListCommand.Range(args.get(0), integer(args.get(1)), integer(args.get(2))));
    table.define(
        "LTRIM",
        3,
        args -> new ListCommand.Trim(args.get(0), integer(args.get(1)), integer(args.get(2))));
    table.define("LINSERT", 4, ListSyntax::insert);
    table.define(
        "LREM", 3, args -> new ListCommand.Remove(args.get(0), integer(args.get(1)), args.get(2)));
  }

  private static Command push(final List<Bytes> args, final End end, final boolean onlyIfPresent) {
    return new ListCommand.Push(args.get(0), end, args.subList(1, args.size()), onlyIfPresent);
  }

  private static Command pop(final List<Bytes> args, final End end) {
    return new ListCommand.Pop(args.get(0), end, Arguments.optionalCount(args, 1));
  }

  private static Command blockingPop(final List<Bytes> args, final End end) {
    return new ListCommand.BlockingPop(
        args.subList(0, args.size() - 1), end, Arguments.timeout(args.getLast()));
  }

  private static Command insert(final List<Bytes> args) {
    final boolean before =
        switch (Arguments.keyword(args.get(1))) {
          case "BEFORE" -> true;
          case "AFTER" -> false;
          default -> throw Arguments.syntaxError();
        };
    return new ListCommand.Insert(args.get(0), before, args.get(2), args.get(3));
  }

  private static ListCommand.Move move(final List<Bytes> args) {
    return new ListCommand.Move(args.get(0), args.get(1), end(args.get(2)), end(args.get(3)));
  }

  private static End end(final Bytes argument) {
    return switch (Arguments.keyword(argument)) {
      case "LEFT" -> End.LEFT;
      case "RIGHT" -> End.RIGHT;
      default -> throw Arguments.syntaxError();
    };
  }

  private static Command position(final List<Bytes> args) {
    long rank = 1;
    OptionalLong count = OptionalLong.empty();
    long maxLength = 0;
    for (int i = 2; i < args.size(); i += 2) {
      if (i + 1 == args.size()) {
        throw Arguments.syntaxError();
      }
      final Bytes value = args.get(i + 1);
      switch (Arguments.keyword(args.get(i))) {
        case "RANK" -> {
          rank = integer(value);
          if (rank == 0) {
            throw new MuninnCommandException(
                "RANK can't be zero: use 1 to start from the first match, 2 from the second ... or"
                    + " use negative to start from the end of the list");
          }
          if (rank == Long.MIN_VALUE) {
            throw new MuninnCommandException(
                "value is out of range, value must between "
                    + -Long.MAX_VALUE
                    + " and "
                    + Long.MAX_VALUE);
          }
        }
        case "COUNT" -> count = OptionalLong.of(notNegative(value, "COUNT"));
        case "MAXLEN" -> maxLength = notNegative(value, "MAXLEN");
        default -> throw Arguments.syntaxError();
      }
    }
    return new ListCommand.Position(args.get(0), args.get(1), rank, count, maxLength);
  }

  private static long notNegative(final Bytes argument, final String option) {
    final long value = Numbers.parseLong(argument).orElse(-1);
    if (value < 0) {
      throw new MuninnCommandException(option + " can't be negative");
    }
    return value;
  }
}
