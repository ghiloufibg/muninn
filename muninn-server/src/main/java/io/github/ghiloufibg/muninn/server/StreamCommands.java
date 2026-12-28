package io.github.ghiloufibg.muninn.server;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.core.StreamId;
import io.github.ghiloufibg.muninn.core.exception.MuninnCommandException;
import io.github.ghiloufibg.muninn.protocol.Resp;
import io.github.ghiloufibg.muninn.protocol.command.StreamCommand;
import io.github.ghiloufibg.muninn.protocol.command.StreamCommand.Source;
import io.github.ghiloufibg.muninn.store.Db;
import io.github.ghiloufibg.muninn.store.RStream;
import io.github.ghiloufibg.muninn.store.StreamEntry;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;

/** Commands on streams alone. Those on consumer groups are in {@link StreamGroupCommands}. */
final class StreamCommands {

  private static final long DEFAULT_TRIM_LIMIT = 10_000;

  private final InstantSource clock;
  private final Propagation propagation;
  private final StreamGroupCommands groups;

  StreamCommands(final InstantSource clock, final Propagation propagation) {
    this.clock = clock;
    this.propagation = propagation;
    this.groups = new StreamGroupCommands(clock, propagation);
  }

  Resp execute(final Db db, final StreamCommand command) {
    return switch (command) {
      case StreamCommand.Add add -> add(db, add);
      case StreamCommand.Length length ->
          Resp.integer(find(db, length.key()).map(RStream::size).orElse(0));
      case StreamCommand.Range range -> range(db, range);
      case StreamCommand.Delete delete -> delete(db, delete);
      case StreamCommand.Trim trim -> trim(db, trim);
      case StreamCommand.SetLastId set -> setLastId(db, set);
      case StreamCommand.Read read -> read(db, read);
      case StreamCommand.DescribeStream describe -> describe(db, describe);
      case StreamCommand.DescribeStreamFully describe -> StreamDescription.of(db, describe);
      default -> groups.execute(db, command);
    };
  }

  /** Fixes what "only new entries" means at the moment a client starts to wait. */
  static StreamCommand.Read startingNow(final Db db, final StreamCommand.Read command) {
    final List<Source> sources =
        command.sources().stream()
            .map(
                source ->
                    new Source(
                        source.key(),
                        source
                            .after()
                            .or(() -> find(db, source.key()).map(RStream::lastId))
                            .or(() -> Optional.of(StreamId.MIN)),
                        false))
            .toList();
    return new StreamCommand.Read(sources, command.count(), command.waiting());
  }

  static Optional<RStream> find(final Db db, final Bytes key) {
    return db.find(key, RStream.class);
  }

  static Resp entryReply(final StreamEntry entry) {
    return Resp.array(Resp.bulk(entry.id().toString()), Resp.bulkArray(entry.fields()));
  }

  private Resp add(final Db db, final StreamCommand.Add command) {
    final Optional<RStream> existing = find(db, command.key());
    if (existing.isEmpty() && command.onlyIfPresent()) {
      return Resp.NullReply.BULK;
    }
    final RStream stream = existing.orElseGet(RStream::new);
    final StreamId id = chooseId(command.id(), stream.lastId());
    stream.append(id, command.fields());
    db.put(command.key(), stream);
    final List<Bytes> logged = new ArrayList<>(List.of(command.key()));
    if (command.trimming().isPresent()) {
      if (trim(stream, command.trimming().get()) > 0) {
        db.put(command.key(), stream);
      }
      logged.addAll(exactTrimming(stream));
    }
    logged.add(Bytes.of(id.toString()));
    logged.addAll(command.fields());
    propagation.replaceWith("XADD", logged.toArray(Bytes[]::new));
    return Resp.bulk(id.toString());
  }

  private StreamId chooseId(final StreamCommand.RequestedId requested, final StreamId last) {
    if (last.equals(StreamId.MAX)) {
      throw new MuninnCommandException(
          "The stream has exhausted the last possible ID, unable to add more items");
    }
    if (requested.millis().isEmpty()) {
      final StreamId now = new StreamId(clock.millis(), 0);
      return now.compareTo(last) > 0 ? now : last.next().orElseThrow();
    }
    final long millis = requested.millis().getAsLong();
    final StreamId id;
    if (requested.sequence().isPresent()) {
      id = new StreamId(millis, requested.sequence().getAsLong());
    } else {
      id = millis == last.millis() ? last.next().orElseThrow() : new StreamId(millis, 0);
    }
    if (id.compareTo(last) <= 0 || requested.sequence().isEmpty() && id.millis() != millis) {
      throw new MuninnCommandException(
          "The ID specified in XADD is equal or smaller than the target stream top item");
    }
    return id;
  }

  private Resp trim(final Db db, final StreamCommand.Trim command) {
    final Optional<RStream> stream = find(db, command.key());
    if (stream.isEmpty()) {
      return Resp.integer(0);
    }
    final long removed = trim(stream.get(), command.trimming());
    if (removed > 0) {
      db.put(command.key(), stream.get());
      final List<Bytes> logged = new ArrayList<>(List.of(command.key()));
      logged.addAll(exactTrimming(stream.get()));
      propagation.replaceWith("XTRIM", logged.toArray(Bytes[]::new));
    }
    return Resp.integer(removed);
  }

  private static long trim(final RStream stream, final StreamCommand.Trimming trimming) {
    final long limit = trimming.limit().orElse(trimming.approximate() ? DEFAULT_TRIM_LIMIT : 0);
    return trimming
        .minId()
        .map(id -> stream.trimBefore(id, trimming.approximate(), limit))
        .orElseGet(() -> stream.trimToSize(trimming.maxLength(), trimming.approximate(), limit));
  }

  /** How far approximate trimming goes depends on the blocks, which a copy may lay out anew. */
  private static List<Bytes> exactTrimming(final RStream stream) {
    return List.of(Bytes.of("MAXLEN"), Bytes.of("="), Bytes.of(stream.size()));
  }

  private static Resp range(final Db db, final StreamCommand.Range command) {
    final Optional<RStream> stream = find(db, command.key());
    if (stream.isEmpty()) {
      return Resp.array();
    }
    if (command.count().orElse(1) == 0) {
      return Resp.NullReply.ARRAY;
    }
    return new Resp.ArrayReply(
        stream
            .get()
            .range(
                command.from(),
                command.to(),
                command.count().orElse(Long.MAX_VALUE),
                command.reversed())
            .stream()
            .map(StreamCommands::entryReply)
            .toList());
  }

  private static Resp delete(final Db db, final StreamCommand.Delete command) {
    final Optional<RStream> stream = find(db, command.key());
    final long removed =
        stream.map(found -> command.ids().stream().filter(found::remove).count()).orElse(0L);
    if (removed > 0) {
      db.put(command.key(), stream.get());
    }
    return Resp.integer(removed);
  }

  private static Resp setLastId(final Db db, final StreamCommand.SetLastId command) {
    final RStream stream =
        find(db, command.key()).orElseThrow(() -> new MuninnCommandException("no such key"));
    if (command.maxDeletedId().isEmpty() && command.id().compareTo(stream.maxDeletedId()) < 0) {
      throw new MuninnCommandException(
          "The ID specified in XSETID is smaller than current max_deleted_entry_id");
    }
    if (stream.last().filter(last -> last.id().compareTo(command.id()) > 0).isPresent()) {
      throw new MuninnCommandException(
          "The ID specified in XSETID is smaller than the target stream top item");
    }
    if (command.entriesAdded().orElse(Long.MAX_VALUE) < stream.size()) {
      throw new MuninnCommandException(
          "The entries_added specified in XSETID is smaller than the target stream length");
    }
    stream.setHistory(
        command.id(),
        command.entriesAdded().orElse(stream.entriesAdded()),
        command.maxDeletedId().orElse(stream.maxDeletedId()));
    db.put(command.key(), stream);
    return Resp.OK;
  }

  private static Resp read(final Db db, final StreamCommand.Read command) {
    final List<Resp> found = new ArrayList<>();
    for (final Source source : command.sources()) {
      final Optional<RStream> stream = find(db, source.key());
      final List<StreamEntry> entries =
          stream.map(existing -> read(existing, source, command.count())).orElse(List.of());
      if (!entries.isEmpty()) {
        found.add(Resp.bulk(source.key()));
        found.add(new Resp.ArrayReply(entries.stream().map(StreamCommands::entryReply).toList()));
      }
    }
    return found.isEmpty() ? Resp.NullReply.ARRAY : new Resp.KeyedReply(found);
  }

  private static List<StreamEntry> read(
      final RStream stream, final Source source, final OptionalLong count) {
    if (source.startsWithLast()) {
      return stream.last().stream().toList();
    }
    return source.after().map(after -> entriesAfter(stream, after, count)).orElse(List.of());
  }

  static List<StreamEntry> entriesAfter(
      final RStream stream, final StreamId after, final OptionalLong count) {
    return after.compareTo(stream.lastId()) >= 0
        ? List.of()
        : stream.range(
            after.next().orElseThrow(), StreamId.MAX, count.orElse(Long.MAX_VALUE), false);
  }

  private static Resp describe(final Db db, final StreamCommand.DescribeStream command) {
    final RStream stream =
        find(db, command.key()).orElseThrow(() -> new MuninnCommandException("no such key"));
    final Optional<StreamEntry> first = stream.first();
    final List<Resp> fields = describeContents(stream);
    fields.addAll(
        List.of(
            Resp.bulk("groups"),
            Resp.integer(stream.groups().size()),
            Resp.bulk("first-entry"),
            first.map(StreamCommands::entryReply).orElse(Resp.NullReply.BULK),
            Resp.bulk("last-entry"),
            stream.last().map(StreamCommands::entryReply).orElse(Resp.NullReply.BULK)));
    return new Resp.MapReply(fields);
  }

  /** What both forms of XINFO STREAM start with. */
  static List<Resp> describeContents(final RStream stream) {
    return new ArrayList<>(
        List.of(
            Resp.bulk("length"),
            Resp.integer(stream.size()),
            Resp.bulk("radix-tree-keys"),
            Resp.integer(stream.blockCount()),
            Resp.bulk("radix-tree-nodes"),
            Resp.integer(stream.blockCount() + 1),
            Resp.bulk("last-generated-id"),
            Resp.bulk(stream.lastId().toString()),
            Resp.bulk("max-deleted-entry-id"),
            Resp.bulk(stream.maxDeletedId().toString()),
            Resp.bulk("entries-added"),
            Resp.integer(stream.entriesAdded()),
            Resp.bulk("recorded-first-entry-id"),
            Resp.bulk(stream.first().map(StreamEntry::id).orElse(StreamId.MIN).toString())));
  }
}
