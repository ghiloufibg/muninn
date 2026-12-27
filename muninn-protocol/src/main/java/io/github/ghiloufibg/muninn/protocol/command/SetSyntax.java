package io.github.ghiloufibg.muninn.protocol.command;

import static io.github.ghiloufibg.muninn.protocol.command.CommandTable.UNLIMITED;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.core.Numbers;
import io.github.ghiloufibg.muninn.core.exception.MuninnCommandException;
import io.github.ghiloufibg.muninn.protocol.command.SetCommand.Operation;
import java.util.List;
import java.util.OptionalInt;

final class SetSyntax {

  private SetSyntax() {}

  static void define(final CommandTable table) {
    table.define("SMOVE", 3, args -> new SetCommand.Move(args.get(0), args.get(1), args.get(2)));
    table.define(
        "SMISMEMBER",
        2,
        UNLIMITED,
        args -> new SetCommand.AreMembers(args.get(0), args.subList(1, args.size())));
    defineStore(table, "SINTERSTORE", Operation.INTERSECTION);
    defineStore(table, "SUNIONSTORE", Operation.UNION);
    defineStore(table, "SDIFFSTORE", Operation.DIFFERENCE);
    table.define("SINTERCARD", 2, UNLIMITED, SetSyntax::countIntersection);
    table.define(
        "SSCAN",
        2,
        UNLIMITED,
        args ->
            new SetCommand.Scan(
                args.get(0), ScanOptions.parse(args.subList(1, args.size()), false)));
    table.define(
        "SADD",
        2,
        UNLIMITED,
        args -> new SetCommand.Add(args.get(0), args.subList(1, args.size())));
    table.define(
        "SREM",
        2,
        UNLIMITED,
        args -> new SetCommand.Remove(args.get(0), args.subList(1, args.size())));
    table.define("SMEMBERS", 1, args -> new SetCommand.Members(args.get(0)));
    table.define("SISMEMBER", 2, args -> new SetCommand.IsMember(args.get(0), args.get(1)));
    table.define("SCARD", 1, args -> new SetCommand.Cardinality(args.get(0)));
    table.define(
        "SPOP", 1, 2, args -> new SetCommand.Pop(args.get(0), Arguments.optionalCount(args, 1)));
    table.define("SRANDMEMBER", 1, 2, SetSyntax::randomMember);
    table.define(
        "SINTER", 1, UNLIMITED, args -> new SetCommand.Combine(Operation.INTERSECTION, args));
    table.define("SUNION", 1, UNLIMITED, args -> new SetCommand.Combine(Operation.UNION, args));
    table.define("SDIFF", 1, UNLIMITED, args -> new SetCommand.Combine(Operation.DIFFERENCE, args));
  }

  private static Command randomMember(final List<Bytes> args) {
    final OptionalInt count =
        args.size() == 1
            ? OptionalInt.empty()
            : OptionalInt.of(
                Arguments.integerBetween(
                    args.get(1), -Integer.MAX_VALUE, Integer.MAX_VALUE, "value is out of range"));
    return new SetCommand.RandomMember(args.get(0), count);
  }

  private static void defineStore(
      final CommandTable table, final String name, final Operation operation) {
    table.define(
        name,
        2,
        UNLIMITED,
        args ->
            new SetCommand.CombineInto(
                args.get(0), new SetCommand.Combine(operation, args.subList(1, args.size()))));
  }

  private static Command countIntersection(final List<Bytes> args) {
    if (Numbers.parseLong(args.getFirst()).orElse(0) < 1) {
      throw new MuninnCommandException("numkeys should be greater than 0");
    }
    final List<Bytes> keys =
        Arguments.countedKeys(
            args,
            Arguments.syntaxError(),
            new MuninnCommandException("Number of keys can't be greater than number of args"));
    final List<Bytes> options = args.subList(keys.size() + 1, args.size());
    if (options.isEmpty()) {
      return new SetCommand.CountIntersection(keys, 0);
    }
    if (options.size() != 2 || !Arguments.keyword(options.getFirst()).equals("LIMIT")) {
      throw Arguments.syntaxError();
    }
    final long limit = Numbers.parseLong(options.getLast()).orElse(-1);
    if (limit < 0) {
      throw new MuninnCommandException("LIMIT can't be negative");
    }
    return new SetCommand.CountIntersection(keys, limit);
  }
}
