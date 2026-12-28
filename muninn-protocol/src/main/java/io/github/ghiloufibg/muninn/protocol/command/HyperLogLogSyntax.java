package io.github.ghiloufibg.muninn.protocol.command;

import static io.github.ghiloufibg.muninn.protocol.command.CommandTable.UNLIMITED;

final class HyperLogLogSyntax {

  private HyperLogLogSyntax() {}

  static void define(final CommandTable table) {
    table.define(
        "PFADD",
        1,
        UNLIMITED,
        args -> new HyperLogLogCommand.Add(args.getFirst(), args.subList(1, args.size())));
    table.define("PFCOUNT", 1, UNLIMITED, HyperLogLogCommand.Count::new);
    table.define(
        "PFMERGE",
        1,
        UNLIMITED,
        args -> new HyperLogLogCommand.Merge(args.getFirst(), args.subList(1, args.size())));
  }
}
