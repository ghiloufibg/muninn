package io.github.ghiloufibg.muninn.server;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.core.Numbers;
import io.github.ghiloufibg.muninn.core.exception.MuninnCommandException;
import java.util.HashMap;
import java.util.Map;

/** Startup settings, named after their redis.conf counterparts where one exists. */
public record ServerConfig(String bind, int port, int databases, int maxBulkBytes) {

  private static final Map<String, String> DEFAULTS =
      Map.of(
          "bind", "127.0.0.1",
          "port", "6379",
          "databases", "16",
          "proto-max-bulk-len", "536870912");

  /** Takes alternating names and values. Anything not named keeps its default. */
  public static ServerConfig of(final String... namesAndValues) {
    final Map<String, String> settings = new HashMap<>();
    for (int i = 0; i < namesAndValues.length; i += 2) {
      settings.put(namesAndValues[i], namesAndValues[i + 1]);
    }
    return from(settings);
  }

  public static ServerConfig from(final Map<String, String> overrides) {
    final Map<String, String> settings = new HashMap<>(DEFAULTS);
    overrides.forEach(
        (name, value) -> {
          if (settings.put(name, value) == null) {
            throw new MuninnCommandException("unknown setting '" + name + "'");
          }
        });
    return new ServerConfig(
        settings.get("bind"),
        integer(settings, "port", 0, 65_535),
        integer(settings, "databases", 1, 1_024),
        integer(settings, "proto-max-bulk-len", 1_024, 1 << 30));
  }

  private static int integer(
      final Map<String, String> settings, final String name, final int minimum, final int maximum) {
    final long value = Numbers.parseLong(Bytes.of(settings.get(name))).orElse(Long.MIN_VALUE);
    if (value < minimum || value > maximum) {
      throw new MuninnCommandException(
          "'" + name + "' must be an integer between " + minimum + " and " + maximum);
    }
    return (int) value;
  }
}
