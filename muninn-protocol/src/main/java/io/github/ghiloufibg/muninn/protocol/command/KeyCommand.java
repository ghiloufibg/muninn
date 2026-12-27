package io.github.ghiloufibg.muninn.protocol.command;

import io.github.ghiloufibg.muninn.core.Bytes;
import java.util.List;

public sealed interface KeyCommand extends Command {

  record Del(List<Bytes> keys) implements KeyCommand {}

  record Exists(List<Bytes> keys) implements KeyCommand {}

  record Type(Bytes key) implements KeyCommand {}

  record Keys(Bytes pattern) implements KeyCommand {}

  record RandomKey() implements KeyCommand {}

  record Rename(Bytes key, Bytes newKey, boolean onlyIfAbsent) implements KeyCommand {}

  record Expire(Bytes key, ExpiryTime time) implements KeyCommand {}

  record TimeToLive(Bytes key, boolean inMillis) implements KeyCommand {}

  record Persist(Bytes key) implements KeyCommand {}

  record ObjectEncoding(Bytes key) implements KeyCommand {}
}
