package io.github.ghiloufibg.muninn.protocol.command;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.core.exception.MuninnCommandException;
import java.util.List;
import java.util.Locale;

/** Turns raw request arguments into validated commands. Stateless and safe to share. */
public final class CommandParser {

  private static final int MAX_QUOTED_NAME = 128;

  private final CommandTable table = new CommandTable();

  public CommandParser() {
    GeneralSyntax.define(table);
    StringSyntax.define(table);
    ListSyntax.define(table);
    HashSyntax.define(table);
    SetSyntax.define(table);
    SortedSetSyntax.define(table);
    StreamSyntax.define(table);
    BitmapSyntax.define(table);
    HyperLogLogSyntax.define(table);
    GeoSyntax.define(table);
  }

  public Command parse(final List<Bytes> request) {
    final String name = request.getFirst().toString();
    final CommandTable.Definition definition = table.find(name.toUpperCase(Locale.ROOT));
    if (definition == null) {
      throw new MuninnCommandException("unknown command '" + abbreviate(name) + "'");
    }
    final List<Bytes> arguments = request.subList(1, request.size());
    if (!definition.acceptsCount(arguments.size())) {
      throw Arguments.wrongArity(name);
    }
    return definition.factory().apply(arguments);
  }

  private static String abbreviate(final String name) {
    return name.length() <= MAX_QUOTED_NAME ? name : name.substring(0, MAX_QUOTED_NAME);
  }
}
