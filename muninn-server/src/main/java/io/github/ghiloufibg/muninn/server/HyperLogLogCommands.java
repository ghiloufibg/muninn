package io.github.ghiloufibg.muninn.server;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.core.exception.MuninnCommandException;
import io.github.ghiloufibg.muninn.protocol.Resp;
import io.github.ghiloufibg.muninn.protocol.command.HyperLogLogCommand;
import io.github.ghiloufibg.muninn.store.Db;
import io.github.ghiloufibg.muninn.store.HyperLogLog;
import io.github.ghiloufibg.muninn.store.RString;
import java.util.List;
import java.util.Optional;

final class HyperLogLogCommands {

  private HyperLogLogCommands() {}

  static Resp execute(final Db db, final HyperLogLogCommand command) {
    return switch (command) {
      case HyperLogLogCommand.Add add -> {
        final Optional<Bytes> stored = db.find(add.key(), RString.class).map(RString::bytes);
        if (stored
            .filter(HyperLogLog::isMarked)
            .filter(text -> add.elements().stream().allMatch(e -> HyperLogLog.covers(text, e)))
            .isPresent()) {
          yield Resp.integer(0);
        }
        final Optional<HyperLogLog> existing = stored.map(HyperLogLogCommands::decode);
        final HyperLogLog log = existing.orElseGet(HyperLogLog::empty);
        boolean changed = existing.isEmpty();
        for (final Bytes element : add.elements()) {
          changed |= log.add(element);
        }
        if (changed) {
          db.put(add.key(), RString.of(log.encode()));
        }
        yield Resp.integer(changed);
      }
      case HyperLogLogCommand.Count count -> Resp.integer(union(db, count.keys()).count());
      case HyperLogLogCommand.Merge merge -> {
        final HyperLogLog merged = union(db, List.of(merge.destination()));
        merged.merge(union(db, merge.sources()));
        db.put(merge.destination(), RString.of(merged.encode()));
        yield Resp.OK;
      }
    };
  }

  private static HyperLogLog union(final Db db, final List<Bytes> keys) {
    final HyperLogLog union = HyperLogLog.empty();
    keys.forEach(key -> find(db, key).ifPresent(union::merge));
    return union;
  }

  private static Optional<HyperLogLog> find(final Db db, final Bytes key) {
    return db.find(key, RString.class).map(RString::bytes).map(HyperLogLogCommands::decode);
  }

  private static HyperLogLog decode(final Bytes text) {
    if (!HyperLogLog.isMarked(text)) {
      throw new MuninnCommandException("WRONGTYPE", "Key is not a valid HyperLogLog string value.");
    }
    return HyperLogLog.decode(text)
        .orElseThrow(
            () -> new MuninnCommandException("INVALIDOBJ", "Corrupted HLL object detected"));
  }
}
