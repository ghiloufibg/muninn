package io.github.ghiloufibg.muninn.server;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.protocol.Resp;
import io.github.ghiloufibg.muninn.protocol.command.BitmapCommand;
import io.github.ghiloufibg.muninn.protocol.command.BitmapCommand.BitRange;
import io.github.ghiloufibg.muninn.protocol.command.BitmapCommand.FieldType;
import io.github.ghiloufibg.muninn.protocol.command.BitmapCommand.Overflow;
import io.github.ghiloufibg.muninn.store.Db;
import io.github.ghiloufibg.muninn.store.RString;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;

/** Stored strings never change, so every write makes a copy of the whole string. */
final class BitmapCommands {

  /** Bits from one offset up to, but not including, another. */
  private record Span(long from, long to) {

    private boolean isEmpty() {
      return from >= to;
    }
  }

  private BitmapCommands() {}

  static Resp execute(final Db db, final BitmapCommand command) {
    return switch (command) {
      case BitmapCommand.SetBit set -> setBit(db, set);
      case BitmapCommand.GetBit get -> Resp.integer(bitAt(read(db, get.key()), get.offset()));
      case BitmapCommand.Count count -> {
        final Bytes value = read(db, count.key());
        yield Resp.integer(
            countOnes(
                value,
                count
                    .range()
                    .map(
                        range ->
                            isReversed(range) ? new Span(0, 0) : resolve(range, value.length()))
                    .orElseGet(() -> new Span(0, value.length() * 8L))));
      }
      case BitmapCommand.Position position -> position(db, position);
      case BitmapCommand.Combine combine -> combine(db, combine);
      case BitmapCommand.ReadFields fields -> {
        final byte[] bits = read(db, fields.key()).array();
        yield new Resp.ArrayReply(
            fields.actions().stream()
                .map(get -> Resp.integer(field(bits, get.type(), get.offset())))
                .toList());
      }
      case BitmapCommand.ChangeFields fields -> changeFields(db, fields);
    };
  }

  private static Bytes read(final Db db, final Bytes key) {
    return db.find(key, RString.class).map(RString::bytes).orElse(Bytes.EMPTY);
  }

  private static Resp setBit(final Db db, final BitmapCommand.SetBit command) {
    final Bytes current = read(db, command.key());
    final boolean previous = bitAt(current, command.offset());
    final int size = (int) (command.offset() / 8) + 1;
    if (previous != command.value() || size > current.length()) {
      final byte[] changed = Arrays.copyOf(current.array(), Math.max(size, current.length()));
      writeBit(changed, command.offset(), command.value());
      db.put(command.key(), RString.of(Bytes.wrap(changed)));
    }
    return Resp.integer(previous);
  }

  private static Resp position(final Db db, final BitmapCommand.Position command) {
    final Optional<RString> found = db.find(command.key(), RString.class);
    if (found.isEmpty()) {
      return Resp.integer(command.value() ? -1 : 0);
    }
    final Bytes value = found.get().bytes();
    final Span span = resolve(command.range(), value.length());
    if (span.isEmpty()) {
      return Resp.integer(-1);
    }
    final long position = indexOf(value, command.value(), span);
    if (position < 0 && !command.value() && !command.endGiven()) {
      return Resp.integer(value.length() * 8L);
    }
    return Resp.integer(position);
  }

  /** Otherwise both ends could be moved to the first byte. BITPOS allows that, as in Redis. */
  private static boolean isReversed(final BitRange range) {
    return range.start() < 0 && range.stop() < 0 && range.start() > range.stop();
  }

  private static Span resolve(final BitRange range, final int length) {
    final long size = range.inBits() ? length * 8L : length;
    final long start = Math.max(0, range.start() < 0 ? size + range.start() : range.start());
    final long stop =
        Math.min(size - 1, Math.max(0, range.stop() < 0 ? size + range.stop() : range.stop()));
    final int scale = range.inBits() ? 1 : 8;
    return start > stop ? new Span(0, 0) : new Span(start * scale, (stop + 1) * scale);
  }

  private static long countOnes(final Bytes value, final Span span) {
    final ByteBuffer bits = ByteBuffer.wrap(value.array());
    long count = 0;
    long offset = span.from();
    while (offset < span.to()) {
      if (offset % 8 == 0 && span.to() - offset >= Long.SIZE) {
        count += Long.bitCount(bits.getLong((int) (offset / 8)));
        offset += Long.SIZE;
      } else {
        count += bitAt(value, offset) ? 1 : 0;
        offset++;
      }
    }
    return count;
  }

  private static long indexOf(final Bytes value, final boolean bit, final Span span) {
    final ByteBuffer bits = ByteBuffer.wrap(value.array());
    final long uninteresting = bit ? 0 : -1;
    long offset = span.from();
    while (offset < span.to()) {
      if (offset % 8 == 0
          && span.to() - offset >= Long.SIZE
          && bits.getLong((int) (offset / 8)) == uninteresting) {
        offset += Long.SIZE;
      } else if (bitAt(value, offset) == bit) {
        return offset;
      } else {
        offset++;
      }
    }
    return -1;
  }

  private static Resp combine(final Db db, final BitmapCommand.Combine command) {
    final List<Bytes> sources = command.keys().stream().map(key -> read(db, key)).toList();
    final int length = sources.stream().mapToInt(Bytes::length).max().orElse(0);
    if (length == 0) {
      db.remove(command.destination());
      return Resp.integer(0);
    }
    final byte[] result = Arrays.copyOf(sources.getFirst().array(), length);
    for (final Bytes source : sources.subList(1, sources.size())) {
      for (int i = 0; i < length; i++) {
        final byte operand = i < source.length() ? source.byteAt(i) : 0;
        result[i] =
            switch (command.operation()) {
              case AND -> (byte) (result[i] & operand);
              case OR -> (byte) (result[i] | operand);
              case XOR -> (byte) (result[i] ^ operand);
              case NOT -> throw new IllegalArgumentException("NOT takes a single key");
            };
      }
    }
    if (command.operation() == BitmapCommand.Operation.NOT) {
      for (int i = 0; i < length; i++) {
        result[i] = (byte) ~result[i];
      }
    }
    db.replace(command.destination(), RString.of(Bytes.wrap(result)));
    return Resp.integer(length);
  }

  private static Resp changeFields(final Db db, final BitmapCommand.ChangeFields command) {
    final Bytes current = read(db, command.key());
    final long lastBit =
        command.actions().stream()
            .filter(action -> !(action instanceof BitmapCommand.GetField))
            .mapToLong(action -> action.offset() + action.type().bits() - 1)
            .max()
            .orElseThrow();
    final byte[] bits =
        Arrays.copyOf(current.array(), Math.max(current.length(), (int) (lastBit / 8) + 1));
    final List<Resp> replies = new ArrayList<>();
    boolean changed = false;
    for (final BitmapCommand.FieldAction action : command.actions()) {
      final long previous = field(bits, action.type(), action.offset());
      final OptionalLong next =
          switch (action) {
            case BitmapCommand.GetField _ -> OptionalLong.of(previous);
            case BitmapCommand.SetField set -> fit(set.type(), set.value(), 0, set.overflow());
            case BitmapCommand.IncrementField increment ->
                fit(increment.type(), previous, increment.delta(), increment.overflow());
          };
      if (next.isEmpty()) {
        replies.add(Resp.NullReply.BULK);
        continue;
      }
      if (!(action instanceof BitmapCommand.GetField)) {
        writeField(bits, action.type(), action.offset(), next.getAsLong());
        changed = true;
      }
      replies.add(
          Resp.integer(
              action instanceof BitmapCommand.IncrementField ? next.getAsLong() : previous));
    }
    if (changed) {
      db.put(command.key(), RString.of(Bytes.wrap(bits)));
    }
    return new Resp.ArrayReply(replies);
  }

  /** Adds two numbers, and is empty if the sum does not fit and must not be forced to. */
  private static OptionalLong fit(
      final FieldType type, final long value, final long delta, final Overflow overflow) {
    final long highest = (1L << (type.signed() ? type.bits() - 1 : type.bits())) - 1;
    final long lowest = type.signed() ? -highest - 1 : 0;
    // Unsigned fields are given their value as if it were unsigned, so a negative one is huge.
    final boolean tooHigh =
        value > highest || !type.signed() && value < 0 || delta > 0 && value > highest - delta;
    // Neither side can overflow: the lowest signed value is negative, and unsigned ones are not.
    final boolean goesBelow = type.signed() ? value < lowest - delta : value + delta < 0;
    final boolean tooLow = !tooHigh && (value < lowest || delta < 0 && goesBelow);
    if (!tooHigh && !tooLow) {
      return OptionalLong.of(value + delta);
    }
    return switch (overflow) {
      case FAIL -> OptionalLong.empty();
      case SATURATE -> OptionalLong.of(tooHigh ? highest : lowest);
      case WRAP -> OptionalLong.of(truncate(type, value + delta));
    };
  }

  private static long truncate(final FieldType type, final long value) {
    final int unused = 64 - type.bits();
    return type.signed() ? value << unused >> unused : value << unused >>> unused;
  }

  private static long field(final byte[] bits, final FieldType type, final long offset) {
    long value = 0;
    for (int i = 0; i < type.bits(); i++) {
      final int index = (int) ((offset + i) / 8);
      final int bit = index < bits.length ? bits[index] >> 7 - (offset + i) % 8 & 1 : 0;
      value = value << 1 | bit;
    }
    return truncate(type, value);
  }

  private static void writeField(
      final byte[] bits, final FieldType type, final long offset, final long value) {
    for (int i = 0; i < type.bits(); i++) {
      writeBit(bits, offset + i, (value >>> type.bits() - 1 - i & 1) == 1);
    }
  }

  private static void writeBit(final byte[] bits, final long offset, final boolean value) {
    final int index = (int) (offset / 8);
    final int mask = 1 << 7 - offset % 8;
    bits[index] = (byte) (value ? bits[index] | mask : bits[index] & ~mask);
  }

  private static boolean bitAt(final Bytes value, final long offset) {
    final long index = offset / 8;
    return index < value.length() && (value.byteAt((int) index) >> 7 - offset % 8 & 1) == 1;
  }
}
