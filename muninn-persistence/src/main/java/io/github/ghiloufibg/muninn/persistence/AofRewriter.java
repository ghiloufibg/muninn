package io.github.ghiloufibg.muninn.persistence;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.core.Numbers;
import io.github.ghiloufibg.muninn.protocol.RespEncoder;
import io.github.ghiloufibg.muninn.store.Db;
import io.github.ghiloufibg.muninn.store.Keyspace;
import io.github.ghiloufibg.muninn.store.RHash;
import io.github.ghiloufibg.muninn.store.RList;
import io.github.ghiloufibg.muninn.store.RSet;
import io.github.ghiloufibg.muninn.store.RSortedSet;
import io.github.ghiloufibg.muninn.store.RString;
import io.github.ghiloufibg.muninn.store.RedisValue;
import io.github.ghiloufibg.muninn.store.ScoredMember;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;
import java.util.OptionalLong;

/** Derives the shortest log that recreates the current keyspace, on the execution thread. */
public final class AofRewriter {

  private static final int ARGUMENTS_PER_COMMAND = 128;
  private static final int DRAIN_THRESHOLD = 64 * 1024;

  private final ChunkedBuffer output = new ChunkedBuffer();
  private final RespEncoder encoder = new RespEncoder();

  private AofRewriter() {}

  public static ChunkedBuffer encode(final Keyspace keyspace) {
    final AofRewriter rewriter = new AofRewriter();
    keyspace.databases().stream().filter(db -> db.size() > 0).forEach(rewriter::writeDatabase);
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
    writeCollection(key, value);
    expiry.ifPresent(at -> write(List.of(Bytes.of("PEXPIREAT"), key, Bytes.of(at))));
  }

  private void writeString(final Bytes key, final RString value, final OptionalLong expiry) {
    final List<Bytes> command = new ArrayList<>(List.of(Bytes.of("SET"), key, value.bytes()));
    expiry.ifPresent(at -> command.addAll(List.of(Bytes.of("PXAT"), Bytes.of(at))));
    write(command);
  }

  private void writeCollection(final Bytes key, final RedisValue value) {
    final List<Bytes> arguments = new ArrayList<>();
    final String command =
        switch (value) {
          case RString _ -> throw new IllegalArgumentException("not a collection");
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
