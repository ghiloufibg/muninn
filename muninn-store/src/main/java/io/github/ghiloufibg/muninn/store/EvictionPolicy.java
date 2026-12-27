package io.github.ghiloufibg.muninn.store;

import java.util.Locale;
import java.util.Optional;
import java.util.stream.Stream;

public enum EvictionPolicy {
  NOEVICTION,
  ALLKEYS_LRU,
  ALLKEYS_RANDOM,
  VOLATILE_TTL;

  public String displayName() {
    return name().toLowerCase(Locale.ROOT).replace('_', '-');
  }

  public static Optional<EvictionPolicy> parse(final String text) {
    return Stream.of(values())
        .filter(policy -> policy.displayName().equals(text.toLowerCase(Locale.ROOT)))
        .findFirst();
  }
}
