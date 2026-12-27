package io.github.ghiloufibg.muninn.persistence;

import java.util.Locale;
import java.util.Optional;
import java.util.stream.Stream;

/** When logged commands are forced from the operating system's cache to the disk. */
public enum FsyncPolicy {
  /** Before any reply is sent. */
  ALWAYS,
  /** About once a second, in the background. */
  EVERYSEC,
  /** Whenever the operating system decides. */
  NO;

  public static Optional<FsyncPolicy> parse(final String text) {
    return Stream.of(values())
        .filter(policy -> policy.name().equals(text.toUpperCase(Locale.ROOT)))
        .findFirst();
  }
}
