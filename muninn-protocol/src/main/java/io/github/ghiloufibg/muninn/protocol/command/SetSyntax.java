package io.github.ghiloufibg.muninn.protocol.command;

import static io.github.ghiloufibg.muninn.protocol.command.CommandTable.UNLIMITED;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.protocol.command.SetCommand.Operation;
import java.util.List;
import java.util.OptionalInt;

final class SetSyntax {

  private SetSyntax() {}

  static void define(final CommandTable table) {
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
}
