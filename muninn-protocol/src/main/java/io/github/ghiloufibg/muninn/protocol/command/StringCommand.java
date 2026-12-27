package io.github.ghiloufibg.muninn.protocol.command;

import io.github.ghiloufibg.muninn.core.Bytes;
import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;

public sealed interface StringCommand extends Command {

  enum Condition {
    ALWAYS,
    IF_ABSENT,
    IF_PRESENT
  }

  record KeyValue(Bytes key, Bytes value) {}

  record Get(Bytes key) implements StringCommand {}

  record GetDel(Bytes key) implements StringCommand, ChangesData {}

  /** Without a new expiry the old one is dropped, unless {@code keepExpiry} is set. */
  record Set(
      Bytes key,
      Bytes value,
      Condition condition,
      boolean returnPrevious,
      Optional<ExpiryTime> expiry,
      boolean keepExpiry)
      implements StringCommand, GrowsMemory {}

  record SetIfAbsent(Bytes key, Bytes value) implements StringCommand, GrowsMemory {}

  record MultiGet(List<Bytes> keys) implements StringCommand {}

  record MultiSet(List<KeyValue> entries) implements StringCommand, GrowsMemory {}

  record Append(Bytes key, Bytes value) implements StringCommand, GrowsMemory {}

  record StrLen(Bytes key) implements StringCommand {}

  record GetRange(Bytes key, long start, long stop) implements StringCommand {}

  record SetRange(Bytes key, int offset, Bytes value) implements StringCommand, GrowsMemory {}

  record IncrBy(Bytes key, long delta) implements StringCommand, GrowsMemory {}

  record IncrByFloat(Bytes key, BigDecimal delta) implements StringCommand, GrowsMemory {}

  /** Changes nothing unless an expiry is given or to be removed. */
  record GetAndExpire(Bytes key, Optional<ExpiryTime> expiry, boolean persist)
      implements StringCommand, ChangesData {}

  /** Sets either every key or, if one of them exists, none. */
  record MultiSetIfAbsent(List<KeyValue> entries) implements StringCommand, GrowsMemory {}
}
