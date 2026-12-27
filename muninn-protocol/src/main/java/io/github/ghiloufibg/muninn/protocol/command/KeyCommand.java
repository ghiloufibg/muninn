package io.github.ghiloufibg.muninn.protocol.command;

import io.github.ghiloufibg.muninn.core.Bytes;
import java.util.List;

public sealed interface KeyCommand extends Command {

  record Del(List<Bytes> keys) implements KeyCommand {}

  record Exists(List<Bytes> keys) implements KeyCommand {}

  record Type(Bytes key) implements KeyCommand {}

  record Keys(Bytes pattern) implements KeyCommand {}
}
