package io.github.ghiloufibg.muninn.protocol.command;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.core.exception.MuninnCommandException;

/** An expiry in milliseconds, either since the epoch or counted from when the command runs. */
public record ExpiryTime(long millis, boolean absolute, String command) {

  private static final long MILLIS_PER_SECOND = 1_000;

  static ExpiryTime ofSeconds(final Bytes argument, final boolean absolute, final String command) {
    final long seconds = Arguments.integer(argument);
    if (Math.abs(seconds) > Long.MAX_VALUE / MILLIS_PER_SECOND || seconds == Long.MIN_VALUE) {
      throw invalid(command);
    }
    return new ExpiryTime(seconds * MILLIS_PER_SECOND, absolute, command);
  }

  static ExpiryTime ofMillis(final Bytes argument, final boolean absolute, final String command) {
    return new ExpiryTime(Arguments.integer(argument), absolute, command);
  }

  ExpiryTime requirePositive() {
    if (millis <= 0) {
      throw invalid(command);
    }
    return this;
  }

  public long toEpochMillis(final long now) {
    if (absolute) {
      return millis;
    }
    if (millis > Long.MAX_VALUE - now) {
      throw invalid(command);
    }
    return now + millis;
  }

  private static MuninnCommandException invalid(final String command) {
    return new MuninnCommandException("invalid expire time in '" + command + "' command");
  }
}
