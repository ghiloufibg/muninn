package io.github.ghiloufibg.muninn.server;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.core.GlobPattern;
import io.github.ghiloufibg.muninn.core.exception.MuninnCommandException;
import io.github.ghiloufibg.muninn.protocol.Resp;
import io.github.ghiloufibg.muninn.protocol.command.KeyCommand;
import io.github.ghiloufibg.muninn.protocol.command.KeyCommand.ExpiryCondition;
import io.github.ghiloufibg.muninn.protocol.command.ScanOptions;
import io.github.ghiloufibg.muninn.store.Db;
import io.github.ghiloufibg.muninn.store.Keyspace;
import io.github.ghiloufibg.muninn.store.RedisValue;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;

final class KeyCommands {

  private static final long KEY_ABSENT = -2;
  private static final long NO_EXPIRY = -1;

  private final Keyspace keyspace;
  private final InstantSource clock;
  private final Propagation propagation;

  KeyCommands(final Keyspace keyspace, final Propagation propagation) {
    this.keyspace = keyspace;
    this.clock = keyspace.clock();
    this.propagation = propagation;
  }

  Resp execute(final Db db, final KeyCommand command) {
    return switch (command) {
      case KeyCommand.Del del -> Resp.integer(del.keys().stream().filter(db::remove).count());
      case KeyCommand.Exists exists ->
          Resp.integer(exists.keys().stream().filter(db::contains).count());
      case KeyCommand.Touch touch ->
          Resp.integer(touch.keys().stream().filter(key -> db.find(key).isPresent()).count());
      case KeyCommand.Copy copy -> Resp.integer(copy(db, copy));
      case KeyCommand.Type type ->
          new Resp.SimpleString(
              db.find(type.key()).map(value -> value.type().displayName()).orElse("none"));
      case KeyCommand.Keys keys ->
          Resp.bulkArray(db.keys(GlobPattern.compile(keys.pattern())::matches));
      case KeyCommand.Scan scan -> scan(db, scan.options());
      case KeyCommand.RandomKey _ -> Resp.bulk(db.randomKey().orElse(null));
      case KeyCommand.Rename rename -> rename(db, rename);
      case KeyCommand.Expire expire -> {
        final long epochMillis = expire.time().toEpochMillis(clock.millis());
        if (!isAllowed(expire.conditions(), db.expiryOf(expire.key()), epochMillis)) {
          yield Resp.integer(0);
        }
        final boolean existed = db.expireAt(expire.key(), epochMillis);
        propagation.replaceWithExpiry(db, expire.key(), epochMillis);
        yield Resp.integer(existed);
      }
      case KeyCommand.TimeToLive ttl -> Resp.integer(timeToLive(db, ttl));
      case KeyCommand.Persist persist -> Resp.integer(db.persist(persist.key()));
      case KeyCommand.MemoryUsage usage -> {
        final OptionalLong bytes = db.sizeInBytes(usage.key());
        yield bytes.isPresent() ? Resp.integer(bytes.getAsLong()) : Resp.NullReply.BULK;
      }
      case KeyCommand.ObjectEncoding object ->
          db.find(object.key())
              .map(value -> Resp.bulk(value.encoding().displayName()))
              .orElse(Resp.NullReply.BULK);
    };
  }

  private static Resp scan(final Db db, final ScanOptions options) {
    final List<Bytes> keys = new ArrayList<>();
    final long next =
        db.scan(
            options.cursor(),
            options.count(),
            (key, value) -> {
              final boolean hasType =
                  options.type().isEmpty()
                      || options.type().get().equals(value.type().displayName());
              if (hasType && options.matches(key)) {
                keys.add(key);
              }
            });
    return scanReply(next, keys);
  }

  static Resp scanReply(final long nextCursor, final List<Bytes> elements) {
    return Resp.array(Resp.bulk(Bytes.of(nextCursor)), Resp.bulkArray(elements));
  }

  private long timeToLive(final Db db, final KeyCommand.TimeToLive command) {
    if (!db.contains(command.key())) {
      return KEY_ABSENT;
    }
    final OptionalLong expiry = db.expiryOf(command.key());
    if (expiry.isEmpty()) {
      return NO_EXPIRY;
    }
    final long millis = expiry.getAsLong() - (command.absolute() ? 0 : clock.millis());
    return command.inMillis() ? millis : (millis + 500) / 1_000;
  }

  private static boolean isAllowed(
      final Set<ExpiryCondition> conditions, final OptionalLong current, final long requested) {
    return conditions.stream()
        .allMatch(
            condition ->
                switch (condition) {
                  case NX -> current.isEmpty();
                  case XX -> current.isPresent();
                  case GT -> current.isPresent() && requested > current.getAsLong();
                  case LT -> current.isEmpty() || requested < current.getAsLong();
                });
  }

  private boolean copy(final Db db, final KeyCommand.Copy command) {
    final int index = command.database().orElse(db.index());
    if (index >= keyspace.databases().size()) {
      throw new MuninnCommandException("DB index is out of range");
    }
    final Db target = keyspace.db(index);
    if (target == db && command.key().equals(command.newKey())) {
      throw new MuninnCommandException("source and destination objects are the same");
    }
    final Optional<RedisValue> value = db.find(command.key());
    if (value.isEmpty() || !command.replace() && target.contains(command.newKey())) {
      return false;
    }
    target.replace(command.newKey(), keyspace.copyOf(value.get()));
    db.expiryOf(command.key()).ifPresent(at -> target.expireAt(command.newKey(), at));
    return true;
  }

  private static Resp rename(final Db db, final KeyCommand.Rename command) {
    if (!db.contains(command.key())) {
      throw new MuninnCommandException("no such key");
    }
    if (!command.onlyIfAbsent()) {
      db.rename(command.key(), command.newKey());
      return Resp.OK;
    }
    if (db.contains(command.newKey())) {
      return Resp.integer(0);
    }
    db.rename(command.key(), command.newKey());
    return Resp.integer(1);
  }
}
