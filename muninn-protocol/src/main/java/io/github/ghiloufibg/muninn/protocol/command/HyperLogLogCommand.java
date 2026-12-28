package io.github.ghiloufibg.muninn.protocol.command;

import io.github.ghiloufibg.muninn.core.Bytes;
import java.util.List;

/** Commands that estimate how many different elements were added. */
public sealed interface HyperLogLogCommand extends Command {

  record Add(Bytes key, List<Bytes> elements) implements HyperLogLogCommand, GrowsMemory {}

  /** Counts what is in any of the keys. */
  record Count(List<Bytes> keys) implements HyperLogLogCommand {}

  /** The destination keeps what it has. */
  record Merge(Bytes destination, List<Bytes> sources) implements HyperLogLogCommand, GrowsMemory {}
}
