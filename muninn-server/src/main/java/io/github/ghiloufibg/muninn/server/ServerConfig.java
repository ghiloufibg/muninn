package io.github.ghiloufibg.muninn.server;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.core.Numbers;
import io.github.ghiloufibg.muninn.core.exception.MuninnCommandException;
import io.github.ghiloufibg.muninn.store.EncodingLimits;
import java.util.HashMap;
import java.util.Map;

/** Startup settings, named after their redis.conf counterparts where one exists. */
public record ServerConfig(
    String bind, int port, int databases, int maxBulkBytes, EncodingLimits encodingLimits) {

  private static final Map<String, String> DEFAULTS =
      Map.ofEntries(
          Map.entry("bind", "127.0.0.1"),
          Map.entry("port", "6379"),
          Map.entry("databases", "16"),
          Map.entry("proto-max-bulk-len", "536870912"),
          Map.entry("compact-max-entries", "128"),
          Map.entry("compact-max-value-bytes", "64"),
          Map.entry("intset-max-entries", "512"));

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
        integer(settings, "proto-max-bulk-len", 1_024, 1 << 30),
        new EncodingLimits(
            integer(settings, "compact-max-entries", 0, 1 << 20),
            integer(settings, "compact-max-value-bytes", 0, 1 << 20),
            integer(settings, "intset-max-entries", 0, 1 << 20)));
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
