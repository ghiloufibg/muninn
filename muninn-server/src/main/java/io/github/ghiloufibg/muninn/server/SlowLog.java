package io.github.ghiloufibg.muninn.server;

import io.github.ghiloufibg.muninn.core.Bytes;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

/** The latest commands that kept the execution thread busy for long. */
final class SlowLog {

  /**
   * One command.
   *
   * @param arguments shortened, so that the log cannot hold on to much memory
   */
  record Entry(
      long id,
      long epochSeconds,
      long micros,
      List<Bytes> arguments,
      String clientAddress,
      Bytes clientName) {}

  private static final int MAX_ARGUMENTS = 32;
  private static final int MAX_ARGUMENT_BYTES = 128;
  private static final Bytes REDACTED = Bytes.of("(redacted)");

  private final Deque<Entry> entries = new ArrayDeque<>();
  private long nextId;
  private long minimumMicros;
  private int maxEntries;

  SlowLog(final long minimumMicros, final int maxEntries) {
    this.minimumMicros = minimumMicros;
    this.maxEntries = maxEntries;
  }

  /** Zero records every command, and a negative number none. */
  void setMinimumMicros(final long micros) {
    minimumMicros = micros;
  }

  void setMaxEntries(final int count) {
    maxEntries = count;
    trim();
  }

  void record(
      final Session session,
      final List<Bytes> arguments,
      final long nanos,
      final long epochMillis) {
    final long micros = TimeUnit.NANOSECONDS.toMicros(nanos);
    // Without arguments, this is a blocked command that is tried again.
    if (minimumMicros < 0 || micros < minimumMicros || arguments.isEmpty()) {
      return;
    }
    entries.addFirst(
        new Entry(
            nextId++,
            TimeUnit.MILLISECONDS.toSeconds(epochMillis),
            micros,
            shorten(withoutPassword(arguments)),
            session.address(),
            session.name()));
    trim();
  }

  private void trim() {
    while (entries.size() > maxEntries) {
      entries.removeLast();
    }
  }

  /** Newest first. */
  List<Entry> latest(final long count) {
    return entries.stream().limit(count).toList();
  }

  int size() {
    return entries.size();
  }

  void clear() {
    entries.clear();
  }

  private static List<Bytes> withoutPassword(final List<Bytes> arguments) {
    final boolean isPassword =
        arguments.size() == 4
            && lowerCase(arguments.get(0)).equals("config")
            && lowerCase(arguments.get(2)).equals("requirepass");
    return isPassword
        ? List.of(arguments.get(0), arguments.get(1), arguments.get(2), REDACTED)
        : arguments;
  }

  private static String lowerCase(final Bytes text) {
    return text.toString().toLowerCase(Locale.ROOT);
  }

  private static List<Bytes> shorten(final List<Bytes> arguments) {
    final boolean isLong = arguments.size() > MAX_ARGUMENTS;
    final int kept = isLong ? MAX_ARGUMENTS - 1 : arguments.size();
    final List<Bytes> shortened = new ArrayList<>(kept + 1);
    for (final Bytes argument : arguments.subList(0, kept)) {
      final int extra = argument.length() - MAX_ARGUMENT_BYTES;
      shortened.add(
          extra <= 0
              ? argument
              : argument
                  .slice(0, MAX_ARGUMENT_BYTES)
                  .concat(Bytes.of("... (" + extra + " more bytes)")));
    }
    if (isLong) {
      shortened.add(Bytes.of("... (" + (arguments.size() - kept) + " more arguments)"));
    }
    return List.copyOf(shortened);
  }
}
