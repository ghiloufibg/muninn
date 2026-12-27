package io.github.ghiloufibg.muninn.protocol.command;

import io.github.ghiloufibg.muninn.core.Bytes;
import java.util.List;

public sealed interface KeyCommand extends Command {

  record Del(List<Bytes> keys) implements KeyCommand, ChangesData {}

  record Exists(List<Bytes> keys) implements KeyCommand {}

  record Type(Bytes key) implements KeyCommand {}

  record Keys(Bytes pattern) implements KeyCommand {}

  record Scan(ScanOptions options) implements KeyCommand {}

  record RandomKey() implements KeyCommand {}

  record Rename(Bytes key, Bytes newKey, boolean onlyIfAbsent) implements KeyCommand, ChangesData {}

  record Expire(Bytes key, ExpiryTime time) implements KeyCommand, ChangesData {}

  record TimeToLive(Bytes key, boolean inMillis) implements KeyCommand {}

  record Persist(Bytes key) implements KeyCommand, ChangesData {}

  record ObjectEncoding(Bytes key) implements KeyCommand {}
}
