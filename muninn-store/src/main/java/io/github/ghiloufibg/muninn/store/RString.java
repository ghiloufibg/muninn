package io.github.ghiloufibg.muninn.store;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.core.Numbers;
import java.util.OptionalLong;

/** Immutable string value. Canonical integers are held as a long instead of their digits. */
public final class RString implements RedisValue {

  private final long number;
  private final Bytes raw;

  private RString(final long number, final Bytes raw) {
    this.number = number;
    this.raw = raw;
  }

  public static RString of(final Bytes bytes) {
    final OptionalLong parsed = Numbers.parseLong(bytes);
    return parsed.isPresent() ? of(parsed.getAsLong()) : new RString(0, bytes);
  }

  public static RString of(final long number) {
    return new RString(number, null);
  }

  public Bytes bytes() {
    return raw == null ? Bytes.of(number) : raw;
  }

  public OptionalLong asLong() {
    return raw == null ? OptionalLong.of(number) : OptionalLong.empty();
  }

  @Override
  public ValueType type() {
    return ValueType.STRING;
  }

  @Override
  public Encoding encoding() {
    return raw == null ? Encoding.INT : Encoding.RAW;
  }

  @Override
  public long sizeInBytes() {
    return MemoryEstimates.OBJECT + (raw == null ? 0 : MemoryEstimates.of(raw));
  }

  @Override
  public boolean isEmpty() {
    return false;
  }
}
