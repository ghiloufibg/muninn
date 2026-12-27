package io.github.ghiloufibg.muninn.server;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.core.Numbers;
import io.github.ghiloufibg.muninn.core.exception.MuninnCommandException;
import java.util.ArrayList;
import java.util.List;

/** When to snapshot automatically: after some seconds, provided enough changes piled up. */
public record SavePoints(List<SavePoint> points) {

  public record SavePoint(long seconds, long changes) {}

  /** Parses pairs such as {@code "3600 1 300 100"}. An empty text disables automatic saving. */
  static SavePoints parse(final String text) {
    final List<SavePoint> points = new ArrayList<>();
    final String[] numbers = text.isBlank() ? new String[0] : text.trim().split("\\s+");
    if (numbers.length % 2 != 0) {
      throw invalid();
    }
    for (int i = 0; i < numbers.length; i += 2) {
      points.add(new SavePoint(positive(numbers[i]), positive(numbers[i + 1])));
    }
    return new SavePoints(List.copyOf(points));
  }

  boolean isEnabled() {
    return !points.isEmpty();
  }

  boolean isDue(final long secondsSinceSave, final long changesSinceSave) {
    return points.stream()
        .anyMatch(point -> secondsSinceSave >= point.seconds && changesSinceSave >= point.changes);
  }

  private static long positive(final String number) {
    return Numbers.parseLong(Bytes.of(number)).stream()
        .filter(value -> value > 0)
        .findFirst()
        .orElseThrow(SavePoints::invalid);
  }

  private static MuninnCommandException invalid() {
    return new MuninnCommandException("'save' must hold pairs of seconds and changes");
  }
}
