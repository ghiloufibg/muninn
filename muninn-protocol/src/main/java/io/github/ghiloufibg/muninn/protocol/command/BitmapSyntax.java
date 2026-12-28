package io.github.ghiloufibg.muninn.protocol.command;

import static io.github.ghiloufibg.muninn.protocol.command.CommandTable.UNLIMITED;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.core.Numbers;
import io.github.ghiloufibg.muninn.core.exception.MuninnCommandException;
import io.github.ghiloufibg.muninn.protocol.command.BitmapCommand.BitRange;
import io.github.ghiloufibg.muninn.protocol.command.BitmapCommand.FieldAction;
import io.github.ghiloufibg.muninn.protocol.command.BitmapCommand.FieldType;
import io.github.ghiloufibg.muninn.protocol.command.BitmapCommand.GetField;
import io.github.ghiloufibg.muninn.protocol.command.BitmapCommand.Operation;
import io.github.ghiloufibg.muninn.protocol.command.BitmapCommand.Overflow;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;

final class BitmapSyntax {

  // Strings hold at most 512 MB.
  private static final long MAX_BITS = 1L << 32;

  private BitmapSyntax() {}

  static void define(final CommandTable table) {
    table.define(
        "SETBIT",
        3,
        args -> new BitmapCommand.SetBit(args.get(0), offset(args.get(1), 0), bit(args.get(2))));
    table.define(
        "GETBIT", 2, args -> new BitmapCommand.GetBit(args.get(0), offset(args.get(1), 0)));
    table.define("BITCOUNT", 1, UNLIMITED, BitmapSyntax::count);
    table.define("BITPOS", 2, UNLIMITED, BitmapSyntax::position);
    table.define("BITOP", 3, UNLIMITED, BitmapSyntax::combine);
    table.define("BITFIELD", 1, UNLIMITED, args -> fields(args, false));
    table.define("BITFIELD_RO", 1, UNLIMITED, args -> fields(args, true));
  }

  private static Command count(final List<Bytes> args) {
    if (args.size() == 1) {
      return new BitmapCommand.Count(args.getFirst(), Optional.empty());
    }
    if (args.size() < 3 || args.size() > 4) {
      throw Arguments.syntaxError();
    }
    return new BitmapCommand.Count(
        args.getFirst(),
        Optional.of(
            new BitRange(
                Arguments.integer(args.get(1)),
                Arguments.integer(args.get(2)),
                args.size() == 4 && isBitUnit(args.get(3)))));
  }

  private static Command position(final List<Bytes> args) {
    if (args.size() > 5) {
      throw Arguments.syntaxError();
    }
    final long bit = Arguments.integer(args.get(1));
    if (bit != 0 && bit != 1) {
      throw new MuninnCommandException("The bit argument must be 1 or 0.");
    }
    final boolean inBits = args.size() == 5 && isBitUnit(args.get(4));
    final long start = args.size() > 2 ? Arguments.integer(args.get(2)) : 0;
    final long stop = args.size() > 3 ? Arguments.integer(args.get(3)) : -1;
    return new BitmapCommand.Position(
        args.getFirst(), bit == 1, new BitRange(start, stop, inBits), args.size() > 3);
  }

  private static boolean isBitUnit(final Bytes argument) {
    return switch (Arguments.keyword(argument)) {
      case "BIT" -> true;
      case "BYTE" -> false;
      default -> throw Arguments.syntaxError();
    };
  }

  private static Command combine(final List<Bytes> args) {
    final Operation operation =
        switch (Arguments.keyword(args.getFirst())) {
          case "AND" -> Operation.AND;
          case "OR" -> Operation.OR;
          case "XOR" -> Operation.XOR;
          case "NOT" -> Operation.NOT;
          default -> throw Arguments.syntaxError();
        };
    if (operation == Operation.NOT && args.size() != 3) {
      throw new MuninnCommandException("BITOP NOT must be called with a single source key.");
    }
    return new BitmapCommand.Combine(operation, args.get(1), args.subList(2, args.size()));
  }

  private static Command fields(final List<Bytes> args, final boolean readOnly) {
    final List<FieldAction> actions = new ArrayList<>();
    final List<GetField> reads = new ArrayList<>();
    Overflow overflow = Overflow.WRAP;
    int next = 1;
    while (next < args.size()) {
      final String action = Arguments.keyword(args.get(next));
      final int remaining = args.size() - next - 1;
      if (action.equals("GET") && remaining >= 2) {
        final FieldType type = type(args.get(next + 1));
        final GetField read = new GetField(type, offset(args.get(next + 2), type.bits()));
        actions.add(read);
        reads.add(read);
        next += 3;
      } else if (action.equals("OVERFLOW") && remaining >= 1) {
        overflow = overflow(args.get(next + 1));
        next += 2;
      } else if ((action.equals("SET") || action.equals("INCRBY")) && remaining >= 3) {
        final FieldType type = type(args.get(next + 1));
        final long offset = offset(args.get(next + 2), type.bits());
        final long operand = Arguments.integer(args.get(next + 3));
        actions.add(
            action.equals("SET")
                ? new BitmapCommand.SetField(type, offset, operand, overflow)
                : new BitmapCommand.IncrementField(type, offset, operand, overflow));
        next += 4;
      } else {
        throw Arguments.syntaxError();
      }
    }
    if (reads.size() == actions.size()) {
      return new BitmapCommand.ReadFields(args.getFirst(), reads);
    }
    if (readOnly) {
      throw new MuninnCommandException("BITFIELD_RO only supports the GET subcommand");
    }
    return new BitmapCommand.ChangeFields(args.getFirst(), actions);
  }

  private static Overflow overflow(final Bytes argument) {
    return switch (Arguments.keyword(argument)) {
      case "WRAP" -> Overflow.WRAP;
      case "SAT" -> Overflow.SATURATE;
      case "FAIL" -> Overflow.FAIL;
      default -> throw new MuninnCommandException("Invalid OVERFLOW type specified");
    };
  }

  private static FieldType type(final Bytes argument) {
    final String text = argument.toString();
    final boolean signed = text.startsWith("i");
    if (signed || text.startsWith("u")) {
      final OptionalLong bits = Numbers.parseLong(Bytes.of(text.substring(1)));
      if (bits.isPresent() && bits.getAsLong() >= 1 && bits.getAsLong() <= (signed ? 64 : 63)) {
        return new FieldType(signed, (int) bits.getAsLong());
      }
    }
    throw new MuninnCommandException(
        "Invalid bitfield type. Use something like i16 u8."
            + " Note that u64 is not supported but i64 is.");
  }

  /** A field may be addressed by its number, as in {@code #2}, instead of by its first bit. */
  private static long offset(final Bytes argument, final int fieldBits) {
    final String text = argument.toString();
    final boolean isNumber = fieldBits > 0 && text.startsWith("#");
    final long value =
        Numbers.parseLong(isNumber ? Bytes.of(text.substring(1)) : argument).orElse(-1);
    final long offset = isNumber ? Math.min(value, MAX_BITS) * fieldBits : value;
    if (offset < 0 || offset >= MAX_BITS) {
      throw new MuninnCommandException("bit offset is not an integer or out of range");
    }
    return offset;
  }

  private static boolean bit(final Bytes argument) {
    return switch (argument.toString()) {
      case "0" -> false;
      case "1" -> true;
      default -> throw new MuninnCommandException("bit is not an integer or out of range");
    };
  }
}
