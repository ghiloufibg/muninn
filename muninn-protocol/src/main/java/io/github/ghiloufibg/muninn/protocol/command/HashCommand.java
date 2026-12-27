package io.github.ghiloufibg.muninn.protocol.command;

import io.github.ghiloufibg.muninn.core.Bytes;
import java.math.BigDecimal;
import java.util.List;

public sealed interface HashCommand extends Command {

  record FieldValue(Bytes field, Bytes value) {}

  record Set(Bytes key, List<FieldValue> entries) implements HashCommand, GrowsMemory {}

  record SetIfAbsent(Bytes key, Bytes field, Bytes value) implements HashCommand, GrowsMemory {}

  record Get(Bytes key, Bytes field) implements HashCommand {}

  record MultiGet(Bytes key, List<Bytes> fields) implements HashCommand {}

  record GetAll(Bytes key) implements HashCommand {}

  record Keys(Bytes key) implements HashCommand {}

  record Values(Bytes key) implements HashCommand {}

  record Delete(Bytes key, List<Bytes> fields) implements HashCommand, ChangesData {}

  record Exists(Bytes key, Bytes field) implements HashCommand {}

  record Length(Bytes key) implements HashCommand {}

  record IncrBy(Bytes key, Bytes field, long delta) implements HashCommand, GrowsMemory {}

  record Scan(Bytes key, ScanOptions options) implements HashCommand {}

  /** As {@link Set}, but older and without a count in its reply. */
  record MultiSet(Bytes key, List<FieldValue> entries) implements HashCommand, GrowsMemory {}

  record IncrByFloat(Bytes key, Bytes field, BigDecimal delta)
      implements HashCommand, GrowsMemory {}

  record ValueLength(Bytes key, Bytes field) implements HashCommand {}
}
