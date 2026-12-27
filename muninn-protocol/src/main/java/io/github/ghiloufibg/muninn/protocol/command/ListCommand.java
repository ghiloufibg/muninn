package io.github.ghiloufibg.muninn.protocol.command;

import io.github.ghiloufibg.muninn.core.Bytes;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;

public sealed interface ListCommand extends Command {

  enum End {
    LEFT,
    RIGHT
  }

  record Push(Bytes key, End end, List<Bytes> values, boolean onlyIfPresent)
      implements ListCommand, GrowsMemory {}

  record Pop(Bytes key, End end, OptionalInt count) implements ListCommand, ChangesData {}

  /** Pops from the first list that has an element, waiting for one if need be. */
  record BlockingPop(List<Bytes> keys, End end, Optional<Duration> timeout)
      implements ListCommand, ChangesData {}

  record Length(Bytes key) implements ListCommand {}

  record Index(Bytes key, long index) implements ListCommand {}

  record SetIndex(Bytes key, long index, Bytes value) implements ListCommand, GrowsMemory {}

  record Range(Bytes key, long start, long stop) implements ListCommand {}

  record Trim(Bytes key, long start, long stop) implements ListCommand, ChangesData {}

  record Insert(Bytes key, boolean before, Bytes pivot, Bytes value)
      implements ListCommand, GrowsMemory {}

  /** Negative counts remove from the tail, and zero removes every match. */
  record Remove(Bytes key, long count, Bytes value) implements ListCommand, ChangesData {}
}
