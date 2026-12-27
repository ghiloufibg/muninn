package io.github.ghiloufibg.muninn.server;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.core.exception.MuninnCommandException;
import io.github.ghiloufibg.muninn.core.exception.MuninnTypeException;
import io.github.ghiloufibg.muninn.protocol.Resp;
import io.github.ghiloufibg.muninn.protocol.command.Arguments;
import io.github.ghiloufibg.muninn.protocol.command.StringCommand;
import io.github.ghiloufibg.muninn.protocol.command.StringCommand.Condition;
import io.github.ghiloufibg.muninn.store.Db;
import io.github.ghiloufibg.muninn.store.RString;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.InstantSource;
import java.util.Arrays;
import java.util.Optional;
import java.util.OptionalLong;

final class StringCommands {

  private static final int MAX_STRING_BYTES = 512 * 1024 * 1024;
  private static final int FLOAT_DECIMALS = 17;

  private final InstantSource clock;
  private final Propagation propagation;

  StringCommands(final InstantSource clock, final Propagation propagation) {
    this.clock = clock;
    this.propagation = propagation;
  }

  Resp execute(final Db db, final StringCommand command) {
    return switch (command) {
      case StringCommand.Get get -> Resp.bulk(read(db, get.key()).orElse(null));
      case StringCommand.GetDel getDel -> {
        final Optional<Bytes> value = read(db, getDel.key());
        db.remove(getDel.key());
        yield Resp.bulk(value.orElse(null));
      }
      case StringCommand.Set set -> set(db, set);
      case StringCommand.SetIfAbsent set -> {
        final boolean absent = !db.contains(set.key());
        if (absent) {
          db.put(set.key(), RString.of(set.value()));
        }
        yield Resp.integer(absent);
      }
      case StringCommand.MultiGet get ->
          new Resp.ArrayReply(get.keys().stream().map(key -> readIfString(db, key)).toList());
      case StringCommand.MultiSet set -> {
        set.entries()
            .forEach(
                entry -> {
                  db.put(entry.key(), RString.of(entry.value()));
                  db.persist(entry.key());
                });
        yield Resp.OK;
      }
      case StringCommand.MultiSetIfAbsent set -> {
        final boolean absent = set.entries().stream().noneMatch(entry -> db.contains(entry.key()));
        if (absent) {
          set.entries().forEach(entry -> db.put(entry.key(), RString.of(entry.value())));
        }
        yield Resp.integer(absent);
      }
      case StringCommand.GetAndExpire get -> getAndExpire(db, get);
      case StringCommand.Append append -> append(db, append);
      case StringCommand.StrLen strLen ->
          Resp.integer(db.find(strLen.key(), RString.class).map(RString::length).orElse(0));
      case StringCommand.GetRange range -> range(db, range);
      case StringCommand.SetRange range -> setRange(db, range);
      case StringCommand.IncrBy incr -> incrementBy(db, incr);
      case StringCommand.IncrByFloat incr -> incrementByFloat(db, incr);
    };
  }

  private Resp getAndExpire(final Db db, final StringCommand.GetAndExpire command) {
    final Optional<Bytes> value = read(db, command.key());
    if (value.isEmpty()) {
      return Resp.NullReply.BULK;
    }
    if (command.expiry().isPresent()) {
      final long epochMillis = command.expiry().get().toEpochMillis(clock.millis());
      db.expireAt(command.key(), epochMillis);
      propagation.replaceWithExpiry(db, command.key(), epochMillis);
    } else if (command.persist()) {
      db.persist(command.key());
      propagation.replaceWith("PERSIST", command.key());
    }
    return Resp.bulk(value.get());
  }

  private Resp set(final Db db, final StringCommand.Set command) {
    final Bytes previous = command.returnPrevious() ? read(db, command.key()).orElse(null) : null;
    final boolean allowed =
        command.condition() == Condition.ALWAYS
            || db.contains(command.key()) == (command.condition() == Condition.IF_PRESENT);
    if (allowed) {
      store(db, command);
    }
    if (command.returnPrevious()) {
      return Resp.bulk(previous);
    }
    return allowed ? Resp.OK : Resp.NullReply.BULK;
  }

  private void store(final Db db, final StringCommand.Set command) {
    final OptionalLong expiry =
        command.expiry().stream().mapToLong(time -> time.toEpochMillis(clock.millis())).findFirst();
    db.put(command.key(), RString.of(command.value()));
    if (expiry.isPresent()) {
      final long epochMillis = expiry.getAsLong();
      db.expireAt(command.key(), epochMillis);
      if (db.contains(command.key())) {
        propagation.replaceWith(
            "SET", command.key(), command.value(), Bytes.of("PXAT"), Bytes.of(epochMillis));
      } else {
        propagation.replaceWith("DEL", command.key());
      }
    } else if (!command.keepExpiry()) {
      db.persist(command.key());
    }
  }

  private static Resp append(final Db db, final StringCommand.Append command) {
    final Bytes current = read(db, command.key()).orElse(Bytes.EMPTY);
    checkLength((long) current.length() + command.value().length());
    final Bytes joined = current.concat(command.value());
    db.put(command.key(), RString.of(joined));
    return Resp.integer(joined.length());
  }

  private static Resp range(final Db db, final StringCommand.GetRange command) {
    final Optional<RString> found = db.find(command.key(), RString.class);
    if (found.isEmpty()
        || command.start() < 0 && command.stop() < 0 && command.start() > command.stop()) {
      return Resp.bulk(Bytes.EMPTY);
    }
    final RString value = found.get();
    // Unlike in list ranges, a stop before the string is clamped to its first byte.
    final long stop = Math.max(command.stop(), -(long) value.length());
    final IndexRange range = IndexRange.resolve(command.start(), stop, value.length());
    return Resp.bulk(value.slice(range.from(), range.to()));
  }

  private static Resp setRange(final Db db, final StringCommand.SetRange command) {
    final Bytes current = read(db, command.key()).orElse(Bytes.EMPTY);
    if (command.value().length() == 0) {
      return Resp.integer(current.length());
    }
    final long end = (long) command.offset() + command.value().length();
    checkLength(end);
    final byte[] result = Arrays.copyOf(current.array(), (int) Math.max(end, current.length()));
    System.arraycopy(
        command.value().array(), 0, result, command.offset(), command.value().length());
    db.put(command.key(), RString.of(Bytes.wrap(result)));
    return Resp.integer(result.length);
  }

  private static Resp incrementBy(final Db db, final StringCommand.IncrBy command) {
    final long current =
        db.find(command.key(), RString.class)
            .map(
                value ->
                    value
                        .asLong()
                        .orElseThrow(() -> new MuninnCommandException(Arguments.NOT_AN_INTEGER)))
            .orElse(0L);
    final long result = addExactly(current, command.delta());
    db.put(command.key(), RString.of(result));
    return Resp.integer(result);
  }

  static long addExactly(final long current, final long delta) {
    try {
      return Math.addExact(current, delta);
    } catch (final ArithmeticException _) {
      throw new MuninnCommandException("increment or decrement would overflow");
    }
  }

  private Resp incrementByFloat(final Db db, final StringCommand.IncrByFloat command) {
    final BigDecimal current =
        read(db, command.key()).map(Arguments::decimal).orElse(BigDecimal.ZERO);
    final Bytes result = add(current, command.delta());
    db.put(command.key(), RString.of(result));
    propagation.replaceWith("SET", command.key(), result, Bytes.of("KEEPTTL"));
    return Resp.bulk(result);
  }

  static Bytes add(final BigDecimal current, final BigDecimal delta) {
    final BigDecimal sum = current.add(delta).setScale(FLOAT_DECIMALS, RoundingMode.HALF_EVEN);
    // Stripping zeros from a zero with a scale is exact, so "0" never prints as "0.000".
    return Bytes.of(sum.stripTrailingZeros().toPlainString());
  }

  private static Optional<Bytes> read(final Db db, final Bytes key) {
    return db.find(key, RString.class).map(RString::bytes);
  }

  private static Resp readIfString(final Db db, final Bytes key) {
    try {
      return Resp.bulk(read(db, key).orElse(null));
    } catch (final MuninnTypeException _) {
      return Resp.NullReply.BULK;
    }
  }

  private static void checkLength(final long length) {
    if (length > MAX_STRING_BYTES) {
      throw new MuninnCommandException("string exceeds maximum allowed size (512MB)");
    }
  }
}
