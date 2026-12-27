package io.github.ghiloufibg.muninn.protocol.command;

import io.github.ghiloufibg.muninn.core.Bytes;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/** Command names with their argument count limits and factories. */
final class CommandTable {

  static final int UNLIMITED = Integer.MAX_VALUE;

  record Definition(int minArguments, int maxArguments, Function<List<Bytes>, Command> factory) {

    boolean acceptsCount(final int arguments) {
      return arguments >= minArguments && arguments <= maxArguments;
    }
  }

  private final Map<String, Definition> definitions = new HashMap<>();

  Definition find(final String name) {
    return definitions.get(name);
  }

  void define(
      final String name, final int arguments, final Function<List<Bytes>, Command> factory) {
    define(name, arguments, arguments, factory);
  }

  void define(
      final String name,
      final int minArguments,
      final int maxArguments,
      final Function<List<Bytes>, Command> factory) {
    definitions.put(name, new Definition(minArguments, maxArguments, factory));
  }
}
