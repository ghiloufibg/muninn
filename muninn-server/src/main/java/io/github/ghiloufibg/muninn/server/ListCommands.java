package io.github.ghiloufibg.muninn.server;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.core.exception.MuninnCommandException;
import io.github.ghiloufibg.muninn.protocol.Resp;
import io.github.ghiloufibg.muninn.protocol.command.ListCommand;
import io.github.ghiloufibg.muninn.protocol.command.ListCommand.End;
import io.github.ghiloufibg.muninn.store.Db;
import io.github.ghiloufibg.muninn.store.EncodingLimits;
import io.github.ghiloufibg.muninn.store.RList;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;

final class ListCommands {

  private final EncodingLimits limits;
  private final Propagation propagation;

  ListCommands(final EncodingLimits limits, final Propagation propagation) {
    this.propagation = propagation;
    this.limits = limits;
  }

  Resp execute(final Db db, final ListCommand command) {
    return switch (command) {
      case ListCommand.Push push -> push(db, push);
      case ListCommand.Pop pop -> pop(db, pop);
      case ListCommand.BlockingPop pop -> popFirstAvailable(db, pop);
      case ListCommand.Length length ->
          Resp.integer(find(db, length.key()).map(RList::size).orElse(0));
      case ListCommand.Index index -> index(db, index);
      case ListCommand.SetIndex set -> setIndex(db, set);
      case ListCommand.Range range -> range(db, range);
      case ListCommand.Trim trim -> trim(db, trim);
      case ListCommand.Insert insert -> insert(db, insert);
      case ListCommand.Remove remove -> remove(db, remove);
    };
  }

  private Resp push(final Db db, final ListCommand.Push command) {
    final Optional<RList> existing = find(db, command.key());
    if (existing.isEmpty() && command.onlyIfPresent()) {
      return Resp.integer(0);
    }
    final RList list = existing.orElseGet(() -> new RList(limits));
    for (final Bytes value : command.values()) {
      if (command.end() == End.LEFT) {
        list.addFirst(value);
      } else {
        list.addLast(value);
      }
    }
    db.put(command.key(), list);
    return Resp.integer(list.size());
  }

  private static Resp pop(final Db db, final ListCommand.Pop command) {
    final Optional<RList> existing = find(db, command.key());
    if (existing.isEmpty()) {
      return command.count().isPresent() ? Resp.NullReply.ARRAY : Resp.NullReply.BULK;
    }
    final RList list = existing.get();
    final int count = Math.min(command.count().orElse(1), list.size());
    final List<Bytes> popped = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      popped.add(command.end() == End.LEFT ? list.removeFirst() : list.removeLast());
    }
    if (count > 0) {
      db.put(command.key(), list);
    }
    return command.count().isPresent() ? Resp.bulkArray(popped) : Resp.bulk(popped.getFirst());
  }

  /** Never waits itself. A null reply tells the engine that there was nothing to pop. */
  private Resp popFirstAvailable(final Db db, final ListCommand.BlockingPop command) {
    for (final Bytes key : command.keys()) {
      if (find(db, key).isPresent()) {
        final Resp value = pop(db, new ListCommand.Pop(key, command.end(), OptionalInt.empty()));
        propagation.replaceWith(command.end() == End.LEFT ? "LPOP" : "RPOP", key);
        return Resp.array(Resp.bulk(key), value);
      }
    }
    return Resp.NullReply.ARRAY;
  }

  private static Resp index(final Db db, final ListCommand.Index command) {
    final Optional<RList> list = find(db, command.key());
    final int index = list.map(l -> IndexRange.resolveIndex(command.index(), l.size())).orElse(-1);
    return index < 0 ? Resp.NullReply.BULK : Resp.bulk(list.orElseThrow().get(index));
  }

  private static Resp setIndex(final Db db, final ListCommand.SetIndex command) {
    final RList list =
        find(db, command.key()).orElseThrow(() -> new MuninnCommandException("no such key"));
    final int index = IndexRange.resolveIndex(command.index(), list.size());
    if (index < 0) {
      throw new MuninnCommandException("index out of range");
    }
    list.set(index, command.value());
    db.put(command.key(), list);
    return Resp.OK;
  }

  private static Resp range(final Db db, final ListCommand.Range command) {
    final Optional<RList> list = find(db, command.key());
    if (list.isEmpty()) {
      return Resp.array();
    }
    final IndexRange range = IndexRange.resolve(command.start(), command.stop(), list.get().size());
    return Resp.bulkArray(list.get().range(range.from(), range.to()));
  }

  private static Resp trim(final Db db, final ListCommand.Trim command) {
    find(db, command.key())
        .ifPresent(
            list -> {
              final IndexRange range =
                  IndexRange.resolve(command.start(), command.stop(), list.size());
              if (range.to() - range.from() < list.size()) {
                list.trim(range.from(), range.to());
                db.put(command.key(), list);
              }
            });
    return Resp.OK;
  }

  private static Resp insert(final Db db, final ListCommand.Insert command) {
    final Optional<RList> existing = find(db, command.key());
    if (existing.isEmpty()) {
      return Resp.integer(0);
    }
    final RList list = existing.get();
    final int pivot = list.indexOf(command.pivot());
    if (pivot < 0) {
      return Resp.integer(-1);
    }
    list.insert(command.before() ? pivot : pivot + 1, command.value());
    db.put(command.key(), list);
    return Resp.integer(list.size());
  }

  private static Resp remove(final Db db, final ListCommand.Remove command) {
    final Optional<RList> list = find(db, command.key());
    if (list.isEmpty()) {
      return Resp.integer(0);
    }
    final long requested = command.count() == 0 ? Integer.MAX_VALUE : command.count();
    // Clamping before negating keeps Long.MIN_VALUE from overflowing.
    final int limit = Math.abs(Math.clamp(requested, -Integer.MAX_VALUE, Integer.MAX_VALUE));
    final int removed = list.get().removeMatching(command.value(), limit, command.count() < 0);
    if (removed > 0) {
      db.put(command.key(), list.get());
    }
    return Resp.integer(removed);
  }

  private static Optional<RList> find(final Db db, final Bytes key) {
    return db.find(key, RList.class);
  }
}
