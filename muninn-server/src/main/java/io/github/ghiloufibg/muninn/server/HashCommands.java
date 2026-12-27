package io.github.ghiloufibg.muninn.server;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.core.Numbers;
import io.github.ghiloufibg.muninn.core.exception.MuninnCommandException;
import io.github.ghiloufibg.muninn.protocol.Resp;
import io.github.ghiloufibg.muninn.protocol.command.Arguments;
import io.github.ghiloufibg.muninn.protocol.command.HashCommand;
import io.github.ghiloufibg.muninn.protocol.command.ScanOptions;
import io.github.ghiloufibg.muninn.store.Db;
import io.github.ghiloufibg.muninn.store.EncodingLimits;
import io.github.ghiloufibg.muninn.store.RHash;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.BiConsumer;

final class HashCommands {

  private final EncodingLimits limits;
  private final Propagation propagation;

  HashCommands(final EncodingLimits limits, final Propagation propagation) {
    this.propagation = propagation;
    this.limits = limits;
  }

  Resp execute(final Db db, final HashCommand command) {
    return switch (command) {
      case HashCommand.Scan scan -> scan(db, scan);
      case HashCommand.Set set -> set(db, set);
      case HashCommand.SetIfAbsent set -> setIfAbsent(db, set);
      case HashCommand.Get get -> Resp.bulk(read(db, get.key(), get.field()));
      case HashCommand.MultiGet get ->
          new Resp.ArrayReply(
              get.fields().stream().map(field -> Resp.bulk(read(db, get.key(), field))).toList());
      case HashCommand.GetAll get ->
          new Resp.MapReply(
              collect(
                  db,
                  get.key(),
                  replies ->
                      (field, value) -> {
                        replies.add(Resp.bulk(field));
                        replies.add(Resp.bulk(value));
                      }));
      case HashCommand.Keys keys ->
          new Resp.ArrayReply(
              collect(db, keys.key(), replies -> (field, value) -> replies.add(Resp.bulk(field))));
      case HashCommand.Values values ->
          new Resp.ArrayReply(
              collect(
                  db, values.key(), replies -> (field, value) -> replies.add(Resp.bulk(value))));
      case HashCommand.Delete delete -> delete(db, delete);
      case HashCommand.Exists exists ->
          Resp.integer(read(db, exists.key(), exists.field()) != null);
      case HashCommand.Length length ->
          Resp.integer(find(db, length.key()).map(RHash::size).orElse(0));
      case HashCommand.IncrBy incr -> incrementBy(db, incr);
      case HashCommand.IncrByFloat incr -> incrementByFloat(db, incr);
      case HashCommand.MultiSet set -> {
        set(db, new HashCommand.Set(set.key(), set.entries()));
        yield Resp.OK;
      }
      case HashCommand.ValueLength value -> {
        final Bytes stored = read(db, value.key(), value.field());
        yield Resp.integer(stored == null ? 0 : stored.length());
      }
    };
  }

  private Resp set(final Db db, final HashCommand.Set command) {
    final RHash hash = findOrNew(db, command.key());
    int added = 0;
    for (final HashCommand.FieldValue entry : command.entries()) {
      added += hash.put(entry.field(), entry.value()) ? 1 : 0;
    }
    db.put(command.key(), hash);
    return Resp.integer(added);
  }

  private Resp setIfAbsent(final Db db, final HashCommand.SetIfAbsent command) {
    final RHash hash = findOrNew(db, command.key());
    if (hash.contains(command.field())) {
      return Resp.integer(0);
    }
    hash.put(command.field(), command.value());
    db.put(command.key(), hash);
    return Resp.integer(1);
  }

  private static Resp delete(final Db db, final HashCommand.Delete command) {
    final Optional<RHash> hash = find(db, command.key());
    if (hash.isEmpty()) {
      return Resp.integer(0);
    }
    final long removed = command.fields().stream().filter(hash.get()::remove).count();
    if (removed > 0) {
      db.put(command.key(), hash.get());
    }
    return Resp.integer(removed);
  }

  private Resp incrementBy(final Db db, final HashCommand.IncrBy command) {
    final RHash hash = findOrNew(db, command.key());
    final Bytes current = hash.get(command.field());
    final long value =
        current == null
            ? 0
            : Numbers.parseLong(current)
                .orElseThrow(() -> new MuninnCommandException("hash value is not an integer"));
    final long result = StringCommands.addExactly(value, command.delta());
    hash.put(command.field(), Bytes.of(result));
    db.put(command.key(), hash);
    return Resp.integer(result);
  }

  private Resp incrementByFloat(final Db db, final HashCommand.IncrByFloat command) {
    final RHash hash = findOrNew(db, command.key());
    final Bytes current = hash.get(command.field());
    final Bytes result =
        StringCommands.add(current == null ? BigDecimal.ZERO : parse(current), command.delta());
    hash.put(command.field(), result);
    db.put(command.key(), hash);
    propagation.replaceWith("HSET", command.key(), command.field(), result);
    return Resp.bulk(result);
  }

  private static BigDecimal parse(final Bytes stored) {
    try {
      return Arguments.decimal(stored);
    } catch (final MuninnCommandException _) {
      throw new MuninnCommandException("hash value is not a float");
    }
  }

  private interface Collector {
    BiConsumer<Bytes, Bytes> into(List<Resp> replies);
  }

  private static List<Resp> collect(final Db db, final Bytes key, final Collector collector) {
    final List<Resp> replies = new ArrayList<>();
    find(db, key).ifPresent(hash -> hash.forEach(collector.into(replies)));
    return replies;
  }

  private static Bytes read(final Db db, final Bytes key, final Bytes field) {
    return find(db, key).map(hash -> hash.get(field)).orElse(null);
  }

  private RHash findOrNew(final Db db, final Bytes key) {
    return find(db, key).orElseGet(() -> new RHash(limits));
  }

  private static Optional<RHash> find(final Db db, final Bytes key) {
    return db.find(key, RHash.class);
  }

  private static Resp scan(final Db db, final HashCommand.Scan command) {
    final Optional<RHash> found = db.find(command.key(), RHash.class);
    if (found.isEmpty()) {
      return KeyCommands.scanReply(0, List.of());
    }
    final ScanOptions options = command.options();
    final List<Bytes> elements = new ArrayList<>();
    final long next =
        found
            .get()
            .scan(
                options.cursor(),
                options.count(),
                (field, value) -> {
                  if (options.matches(field)) {
                    elements.add(field);
                    elements.add(value);
                  }
                });
    return KeyCommands.scanReply(next, elements);
  }
}
