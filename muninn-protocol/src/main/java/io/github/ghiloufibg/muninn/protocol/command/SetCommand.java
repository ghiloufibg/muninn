package io.github.ghiloufibg.muninn.protocol.command;

import io.github.ghiloufibg.muninn.core.Bytes;
import java.util.List;
import java.util.OptionalInt;

public sealed interface SetCommand extends Command {

  enum Operation {
    INTERSECTION,
    UNION,
    DIFFERENCE
  }

  record Add(Bytes key, List<Bytes> members) implements SetCommand, GrowsMemory {}

  record Remove(Bytes key, List<Bytes> members) implements SetCommand, ChangesData {}

  record Members(Bytes key) implements SetCommand {}

  record IsMember(Bytes key, Bytes member) implements SetCommand {}

  record Cardinality(Bytes key) implements SetCommand {}

  record Pop(Bytes key, OptionalInt count) implements SetCommand, ChangesData {}

  /** A negative count allows the same member to be returned more than once. */
  record RandomMember(Bytes key, OptionalInt count) implements SetCommand {}

  record Combine(Operation operation, List<Bytes> keys) implements SetCommand {}

  record Scan(Bytes key, ScanOptions options) implements SetCommand {}

  record Move(Bytes source, Bytes destination, Bytes member) implements SetCommand, GrowsMemory {}

  record AreMembers(Bytes key, List<Bytes> members) implements SetCommand {}

  record CombineInto(Bytes destination, Combine source) implements SetCommand, GrowsMemory {}

  /** A limit of zero means to count everything. */
  record CountIntersection(List<Bytes> keys, long limit) implements SetCommand {}
}
