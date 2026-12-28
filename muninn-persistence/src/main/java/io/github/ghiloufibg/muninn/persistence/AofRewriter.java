package io.github.ghiloufibg.muninn.persistence;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.core.Numbers;
import io.github.ghiloufibg.muninn.core.StreamId;
import io.github.ghiloufibg.muninn.protocol.RespEncoder;
import io.github.ghiloufibg.muninn.store.Db;
import io.github.ghiloufibg.muninn.store.Keyspace;
import io.github.ghiloufibg.muninn.store.RHash;
import io.github.ghiloufibg.muninn.store.RList;
import io.github.ghiloufibg.muninn.store.RSet;
import io.github.ghiloufibg.muninn.store.RSortedSet;
import io.github.ghiloufibg.muninn.store.RStream;
import io.github.ghiloufibg.muninn.store.RString;
import io.github.ghiloufibg.muninn.store.RedisValue;
import io.github.ghiloufibg.muninn.store.ScoredMember;
import io.github.ghiloufibg.muninn.store.StreamEntry;
import io.github.ghiloufibg.muninn.store.StreamGroup;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;

/** Derives the shortest log that recreates the current keyspace, on the execution thread. */
public final class AofRewriter {

  private static final int ARGUMENTS_PER_COMMAND = 128;
  private static final int DRAIN_THRESHOLD = 64 * 1024;

  /** A multiple of the three arguments that describe a delivery. */
  private static final int PENDING_ARGUMENTS_PER_COMMAND = 300;

  private final ChunkedBuffer output = new ChunkedBuffer();
  private final RespEncoder encoder = new RespEncoder();

  private AofRewriter() {}

  /** The position is the one that the keyspace has reached. */
  public static ChunkedBuffer encode(
      final Keyspace keyspace, final Optional<ReplicationPosition> position) {
    final AofRewriter rewriter = new AofRewriter();
    keyspace.databases().stream().filter(db -> db.size() > 0).forEach(rewriter::writeDatabase);
    position.ifPresent(reached -> rewriter.write(reached.toCommand(Optional.empty())));
    rewriter.drain();
    return rewriter.output;
  }

  private void writeDatabase(final Db db) {
    write(List.of(Bytes.of("SELECT"), Bytes.of(db.index())));
    db.forEach(this::writeEntry);
  }

  private void writeEntry(final Bytes key, final RedisValue value, final OptionalLong expiry) {
    if (value instanceof RString string) {
      writeString(key, string, expiry);
      return;
    }
    if (value instanceof RStream stream) {
      writeStream(key, stream);
    } else {
      writeCollection(key, value);
    }
    expiry.ifPresent(at -> write(List.of(Bytes.of("PEXPIREAT"), key, Bytes.of(at))));
  }

  private void writeString(final Bytes key, final RString value, final OptionalLong expiry) {
    final List<Bytes> command = new ArrayList<>(List.of(Bytes.of("SET"), key, value.bytes()));
    expiry.ifPresent(at -> command.addAll(List.of(Bytes.of("PXAT"), Bytes.of(at))));
    write(command);
  }

  private void writeStream(final Bytes key, final RStream stream) {
    for (final StreamEntry entry :
        stream.range(StreamId.MIN, StreamId.MAX, Long.MAX_VALUE, false)) {
      final List<Bytes> command = command("XADD", key, entry.id());
      command.addAll(entry.fields());
      write(command);
    }
    if (stream.size() == 0) {
      // Only creating a group can create an empty stream.
      write(command("XGROUP", "CREATE", key, "-", 0, "MKSTREAM"));
      write(command("XGROUP", "DESTROY", key, "-"));
    }
    write(
        command(
            "XSETID",
            key,
            stream.lastId(),
            "ENTRIESADDED",
            stream.entriesAdded(),
            "MAXDELETEDID",
            stream.maxDeletedId()));
    stream.groups().forEach((name, group) -> writeGroup(key, name, group));
  }

  private void writeGroup(final Bytes key, final Bytes name, final StreamGroup group) {
    final long entriesRead = group.entriesRead().orElse(-1);
    write(
        command("XGROUP", "CREATE", key, name, group.lastDelivered(), "ENTRIESREAD", entriesRead));
    for (final Bytes consumer : group.consumers()) {
      final List<Bytes> pending = new ArrayList<>();
      for (final StreamId id : group.pendingOf(consumer)) {
        final StreamGroup.Pending delivery = group.pending().get(id);
        pending.addAll(command(id, delivery.deliveredAt(), delivery.deliveries()));
      }
      int start = 0;
      do {
        final int end = Math.min(pending.size(), start + PENDING_ARGUMENTS_PER_COMMAND);
        final List<Bytes> command =
            command(
                "XGROUPSTATE",
                key,
                name,
                group.lastDelivered(),
                entriesRead,
                consumer,
                group.lastSeen(consumer),
                group.lastActive(consumer));
        command.addAll(pending.subList(start, end));
        write(command);
        start = end;
      } while (start < pending.size());
    }
  }

  private static List<Bytes> command(final Object... parts) {
    final List<Bytes> command = new ArrayList<>();
    for (final Object part : parts) {
      command.add(part instanceof Bytes bytes ? bytes : Bytes.of(part.toString()));
    }
    return command;
  }

  private void writeCollection(final Bytes key, final RedisValue value) {
    final List<Bytes> arguments = new ArrayList<>();
    final String command =
        switch (value) {
          case RString _, RStream _ -> throw new IllegalArgumentException("not a collection");
          case RList list -> {
            arguments.addAll(list.range(0, list.size()));
            yield "RPUSH";
          }
          case RHash hash -> {
            hash.forEach((field, fieldValue) -> arguments.addAll(List.of(field, fieldValue)));
            yield "HSET";
          }
          case RSet set -> {
            arguments.addAll(set.members());
            yield "SADD";
          }
          case RSortedSet set -> {
            for (final ScoredMember entry : set.range(0, set.size())) {
              arguments.addAll(List.of(Bytes.of(Numbers.format(entry.score())), entry.member()));
            }
            yield "ZADD";
          }
        };
    // Large collections are split so that replaying them never needs one enormous command.
    for (int start = 0; start < arguments.size(); start += ARGUMENTS_PER_COMMAND) {
      final List<Bytes> request = new ArrayList<>(List.of(Bytes.of(command), key));
      request.addAll(
          arguments.subList(start, Math.min(arguments.size(), start + ARGUMENTS_PER_COMMAND)));
      write(request);
    }
  }

  private void write(final List<Bytes> command) {
    encoder.encodeRequest(command);
    if (encoder.length() >= DRAIN_THRESHOLD) {
      drain();
    }
  }

  private void drain() {
    try {
      encoder.drainTo(output);
    } catch (final IOException impossible) {
      throw new UncheckedIOException(impossible);
    }
  }
}
