package io.github.ghiloufibg.muninn.protocol.command;

import static io.github.ghiloufibg.muninn.protocol.command.Arguments.integer;
import static io.github.ghiloufibg.muninn.protocol.command.CommandTable.UNLIMITED;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.protocol.command.ListCommand.End;
import java.util.List;

final class ListSyntax {

  private ListSyntax() {}

  static void define(final CommandTable table) {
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
}
