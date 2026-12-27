package io.github.ghiloufibg.muninn.store;

import java.time.Instant;
import java.time.InstantSource;

final class MutableClock implements InstantSource {

  private long now = 1_000_000;

  void advance(final long millis) {
    now += millis;
  }

  @Override
  public Instant instant() {
    return Instant.ofEpochMilli(now);
  }

  @Override
  public long millis() {
    return now;
  }
}
