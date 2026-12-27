package io.github.ghiloufibg.muninn.server;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.core.GlobPattern;
import io.github.ghiloufibg.muninn.core.exception.MuninnCommandException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Consumer;

/** Current settings by name. Only those with an updater can change while the server runs. */
final class ConfigRegistry {

  private final Map<String, String> values;
  private final Map<String, Consumer<String>> updaters = new HashMap<>();

  ConfigRegistry(final Map<String, String> initial) {
    this.values = new TreeMap<>(initial);
  }

  /** The updater must reject invalid values by throwing, before it changes anything. */
  void allowUpdates(final String name, final Consumer<String> updater) {
    updaters.put(name, updater);
  }

  Map<String, String> matching(final List<Bytes> patterns) {
    final List<GlobPattern> compiled = patterns.stream().map(GlobPattern::compile).toList();
    final Map<String, String> matches = new TreeMap<>(values);
    matches.keySet().removeIf(name -> compiled.stream().noneMatch(p -> p.matches(Bytes.of(name))));
    return matches;
  }

  /** Records a value that something other than a client changed. */
  void record(final String name, final String value) {
    values.put(name, value);
  }

  void update(final String name, final String value) {
    final Consumer<String> updater = updaters.get(name);
    if (updater == null) {
      throw new MuninnCommandException(
          values.containsKey(name)
              ? "CONFIG SET failed - can't set immutable config '" + name + "'"
              : "Unknown option or number of arguments for CONFIG SET - '" + name + "'");
    }
    updater.accept(value);
    values.put(name, value);
  }
}
