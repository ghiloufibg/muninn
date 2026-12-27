package io.github.ghiloufibg.muninn.protocol.command;

import static io.github.ghiloufibg.muninn.protocol.command.CommandTable.UNLIMITED;

import io.github.ghiloufibg.muninn.core.Bytes;
import java.util.ArrayList;
import java.util.List;

final class HashSyntax {

  private HashSyntax() {}

  static void define(final CommandTable table) {
    table.define(
        "HMSET",
        3,
        UNLIMITED,
        args -> new HashCommand.MultiSet(args.get(0), entries(args, "hmset")));
    table.define(
        "HINCRBYFLOAT",
        3,
        args ->
            new HashCommand.IncrByFloat(args.get(0), args.get(1), Arguments.decimal(args.get(2))));
    table.define("HSTRLEN", 2, args -> new HashCommand.ValueLength(args.get(0), args.get(1)));
    table.define(
        "HSCAN",
        2,
        UNLIMITED,
        args ->
            new HashCommand.Scan(
                args.get(0), ScanOptions.parse(args.subList(1, args.size()), false)));
    table.define(
        "HSET", 3, UNLIMITED, args -> new HashCommand.Set(args.get(0), entries(args, "hset")));
    table.define(
        "HSETNX", 3, args -> new HashCommand.SetIfAbsent(args.get(0), args.get(1), args.get(2)));
    table.define("HGET", 2, args -> new HashCommand.Get(args.get(0), args.get(1)));
    table.define(
        "HMGET",
        2,
        UNLIMITED,
        args -> new HashCommand.MultiGet(args.get(0), args.subList(1, args.size())));
    table.define("HGETALL", 1, args -> new HashCommand.GetAll(args.get(0)));
    table.define("HKEYS", 1, args -> new HashCommand.Keys(args.get(0)));
    table.define("HVALS", 1, args -> new HashCommand.Values(args.get(0)));
    table.define(
        "HDEL",
        2,
        UNLIMITED,
        args -> new HashCommand.Delete(args.get(0), args.subList(1, args.size())));
    table.define("HEXISTS", 2, args -> new HashCommand.Exists(args.get(0), args.get(1)));
    table.define("HLEN", 1, args -> new HashCommand.Length(args.get(0)));
    table.define(
        "HINCRBY",
        3,
        args -> new HashCommand.IncrBy(args.get(0), args.get(1), Arguments.integer(args.get(2))));
  }

  private static List<HashCommand.FieldValue> entries(
      final List<Bytes> args, final String command) {
    if (args.size() % 2 == 0) {
      throw Arguments.wrongArity(command);
    }
    final List<HashCommand.FieldValue> entries = new ArrayList<>(args.size() / 2);
    for (int i = 1; i < args.size(); i += 2) {
      entries.add(new HashCommand.FieldValue(args.get(i), args.get(i + 1)));
    }
    return entries;
  }
}
