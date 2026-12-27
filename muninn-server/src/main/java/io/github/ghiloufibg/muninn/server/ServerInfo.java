package io.github.ghiloufibg.muninn.server;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;

/** Sections of the INFO reply, each rendered on demand by the component that owns the data. */
final class ServerInfo {

  static final String VERSION = "1.1.0";

  private static final Set<String> EVERYTHING = Set.of("all", "everything", "default");

  private final Map<String, Supplier<Map<String, Object>>> sections = new LinkedHashMap<>();

  void addSection(final String name, final Supplier<Map<String, Object>> fields) {
    sections.put(name, fields);
  }

  String render(final Optional<String> requested) {
    final StringBuilder text = new StringBuilder();
    sections.forEach(
        (name, fields) -> {
          if (requested.isEmpty()
              || EVERYTHING.contains(requested.get())
              || requested.get().equals(name)) {
            appendSection(text, name, fields.get());
          }
        });
    return text.toString();
  }

  private static void appendSection(
      final StringBuilder text, final String name, final Map<String, Object> fields) {
    if (!text.isEmpty()) {
      text.append("\r\n");
    }
    text.append("# ")
        .append(Character.toUpperCase(name.charAt(0)))
        .append(name.substring(1))
        .append("\r\n");
    fields.forEach((field, value) -> text.append(field).append(':').append(value).append("\r\n"));
  }
}
