package io.github.ghiloufibg.muninn.protocol.command;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.core.exception.MuninnCommandException;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;

/** Turns raw request arguments into validated commands. Stateless and safe to share. */
public final class CommandParser {

  private static final int UNLIMITED = Integer.MAX_VALUE;
  private static final int MAX_QUOTED_NAME = 128;

  private record Definition(
      int minArguments, int maxArguments, Function<List<Bytes>, Command> factory) {}

  private final Map<String, Definition> definitions = new HashMap<>();

  public CommandParser() {
    defineConnectionCommands();
    defineKeyCommands();
    defineStringCommands();
  }

  public Command parse(final List<Bytes> request) {
    final String name = request.getFirst().toString();
    final Definition definition = definitions.get(name.toUpperCase(Locale.ROOT));
    if (definition == null) {
      throw new MuninnCommandException("unknown command '" + abbreviate(name) + "'");
    }
    final List<Bytes> arguments = request.subList(1, request.size());
    if (arguments.size() < definition.minArguments || arguments.size() > definition.maxArguments) {
      throw wrongArity(name);
    }
    return definition.factory.apply(arguments);
  }

  private void defineConnectionCommands() {
    define("PING", 0, 1, args -> new ConnectionCommand.Ping(args.stream().findFirst()));
    define("ECHO", 1, 1, args -> new ConnectionCommand.Echo(args.get(0)));
    define("QUIT", 0, UNLIMITED, args -> new ConnectionCommand.Quit());
  }

  private void defineKeyCommands() {
    define("DEL", 1, UNLIMITED, KeyCommand.Del::new);
    define("EXISTS", 1, UNLIMITED, KeyCommand.Exists::new);
    define("TYPE", 1, 1, args -> new KeyCommand.Type(args.get(0)));
    define("KEYS", 1, 1, args -> new KeyCommand.Keys(args.get(0)));
  }

  private void defineStringCommands() {
    define("GET", 1, 1, args -> new StringCommand.Get(args.get(0)));
    define("SET", 2, 2, args -> new StringCommand.Set(args.get(0), args.get(1)));
  }

  private void define(
      final String name,
      final int minArguments,
      final int maxArguments,
      final Function<List<Bytes>, Command> factory) {
    definitions.put(name, new Definition(minArguments, maxArguments, factory));
  }

  private static MuninnCommandException wrongArity(final String name) {
    return new MuninnCommandException(
        "wrong number of arguments for '" + name.toLowerCase(Locale.ROOT) + "' command");
  }

  private static String abbreviate(final String name) {
    return name.length() <= MAX_QUOTED_NAME ? name : name.substring(0, MAX_QUOTED_NAME);
  }
}
