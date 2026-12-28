package io.github.ghiloufibg.muninn.protocol.command;

import io.github.ghiloufibg.muninn.core.Bytes;
import java.util.List;
import java.util.OptionalInt;
import java.util.Set;

public sealed interface KeyCommand extends Command {

  record Del(List<Bytes> keys) implements KeyCommand, ChangesData {}

  record Exists(List<Bytes> keys) implements KeyCommand {}

  record Type(Bytes key) implements KeyCommand {}

  record Keys(Bytes pattern) implements KeyCommand {}

  record Scan(ScanOptions options) implements KeyCommand {}

  record RandomKey() implements KeyCommand {}

  record Rename(Bytes key, Bytes newKey, boolean onlyIfAbsent) implements KeyCommand, ChangesData {}

  record Expire(Bytes key, ExpiryTime time, Set<ExpiryCondition> conditions)
      implements KeyCommand, ChangesData {}

  record TimeToLive(Bytes key, boolean inMillis, boolean absolute) implements KeyCommand {}

  record Persist(Bytes key) implements KeyCommand, ChangesData {}

  record ObjectEncoding(Bytes key) implements KeyCommand {}

  enum ExpiryCondition {
    /** Only if the key has no expiry. */
    NX,
    /** Only if the key has an expiry. */
    XX,
    /** Only if the new expiry is later. A key without one never expires, so nothing is later. */
    GT,
    /** Only if the new expiry is earlier. */
    LT
  }

  record Touch(List<Bytes> keys) implements KeyCommand {}

  /** Copies within the selected database unless another one is given. */
  record Copy(Bytes key, Bytes newKey, OptionalInt database, boolean replace)
      implements KeyCommand, GrowsMemory {}

  /** The estimated size of a key and its value, in bytes. */
  record MemoryUsage(Bytes key) implements KeyCommand {}
}
