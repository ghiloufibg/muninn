package io.github.ghiloufibg.muninn.server;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.core.GlobPattern;
import io.github.ghiloufibg.muninn.core.exception.MuninnCommandException;
import io.github.ghiloufibg.muninn.protocol.Resp;
import io.github.ghiloufibg.muninn.protocol.command.KeyCommand;
import io.github.ghiloufibg.muninn.protocol.command.ScanOptions;
import io.github.ghiloufibg.muninn.store.Db;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.List;
import java.util.OptionalLong;

final class KeyCommands {

  private static final long KEY_ABSENT = -2;
  private static final long NO_EXPIRY = -1;

  private final InstantSource clock;
  private final Propagation propagation;

  KeyCommands(final InstantSource clock, final Propagation propagation) {
    this.clock = clock;
    this.propagation = propagation;
  }

  Resp execute(final Db db, final KeyCommand command) {
    return switch (command) {
      case KeyCommand.Del del -> Resp.integer(del.keys().stream().filter(db::remove).count());
      case KeyCommand.Exists exists ->
          Resp.integer(exists.keys().stream().filter(db::contains).count());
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
        final boolean existed = db.expireAt(expire.key(), epochMillis);
        propagation.replaceWithExpiry(db, expire.key(), epochMillis);
        yield Resp.integer(existed);
      }
      case KeyCommand.TimeToLive ttl -> Resp.integer(timeToLive(db, ttl));
      case KeyCommand.Persist persist -> Resp.integer(db.persist(persist.key()));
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
    final long millis = expiry.getAsLong() - clock.millis();
    return command.inMillis() ? millis : (millis + 500) / 1_000;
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
