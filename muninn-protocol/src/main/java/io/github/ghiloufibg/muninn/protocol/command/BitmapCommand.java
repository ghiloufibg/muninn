package io.github.ghiloufibg.muninn.protocol.command;

import io.github.ghiloufibg.muninn.core.Bytes;
import java.util.List;
import java.util.Optional;

/** Commands that treat a string as an array of bits, the first being the highest of its byte. */
public sealed interface BitmapCommand extends Command {

  enum Operation {
    AND,
    OR,
    XOR,
    NOT
  }

  /** Both ends are included, and negative ones count from the end. */
  record BitRange(long start, long stop, boolean inBits) {}

  record SetBit(Bytes key, long offset, boolean value) implements BitmapCommand, GrowsMemory {}

  record GetBit(Bytes key, long offset) implements BitmapCommand {}

  record Count(Bytes key, Optional<BitRange> range) implements BitmapCommand {}

  /**
   * Finds the first bit of a kind.
   *
   * @param endGiven otherwise the string counts as if zeros followed it
   */
  record Position(Bytes key, boolean value, BitRange range, boolean endGiven)
      implements BitmapCommand {}

  record Combine(Operation operation, Bytes destination, List<Bytes> keys)
      implements BitmapCommand, GrowsMemory {}

  /** An integer of up to 64 bits, or up to 63 if unsigned. */
  record FieldType(boolean signed, int bits) {}

  enum Overflow {
    WRAP,
    SATURATE,
    FAIL
  }

  sealed interface FieldAction {
    FieldType type();

    long offset();
  }

  record GetField(FieldType type, long offset) implements FieldAction {}

  record SetField(FieldType type, long offset, long value, Overflow overflow)
      implements FieldAction {}

  record IncrementField(FieldType type, long offset, long delta, Overflow overflow)
      implements FieldAction {}

  record ReadFields(Bytes key, List<GetField> actions) implements BitmapCommand {}

  record ChangeFields(Bytes key, List<FieldAction> actions) implements BitmapCommand, GrowsMemory {}
}
