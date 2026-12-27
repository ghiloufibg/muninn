package io.github.ghiloufibg.muninn.protocol.command;

import io.github.ghiloufibg.muninn.core.Bytes;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;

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
      implements Blocking, ChangesData {}

  record Length(Bytes key) implements ListCommand {}

  record Index(Bytes key, long index) implements ListCommand {}

  record SetIndex(Bytes key, long index, Bytes value) implements ListCommand, GrowsMemory {}

  record Range(Bytes key, long start, long stop) implements ListCommand {}

  record Trim(Bytes key, long start, long stop) implements ListCommand, ChangesData {}

  record Insert(Bytes key, boolean before, Bytes pivot, Bytes value)
      implements ListCommand, GrowsMemory {}

  /** Negative counts remove from the tail, and zero removes every match. */
  record Remove(Bytes key, long count, Bytes value) implements ListCommand, ChangesData {}

  /** Commands that wait until one of their lists has an element. */
  sealed interface Blocking extends ListCommand permits BlockingPop, BlockingMove {

    List<Bytes> keys();

    /** Empty to wait forever. */
    Optional<Duration> timeout();
  }

  record Move(Bytes source, Bytes destination, End from, End to)
      implements ListCommand, GrowsMemory {}

  record BlockingMove(Move move, Optional<Duration> timeout) implements Blocking, GrowsMemory {

    @Override
    public List<Bytes> keys() {
      return List.of(move.source());
    }
  }

  /**
   * Finds matches in the order of their distance from one end.
   *
   * @param rank which match to start with, counting from the tail if negative
   * @param count how many to return, where zero means all; if empty, just one
   * @param maxLength how many elements to look at, where zero means all
   */
  record Position(Bytes key, Bytes element, long rank, OptionalLong count, long maxLength)
      implements ListCommand {}
}
