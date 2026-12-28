package io.github.ghiloufibg.muninn.persistence;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.core.StreamId;
import io.github.ghiloufibg.muninn.store.Db;
import io.github.ghiloufibg.muninn.store.EncodingLimits;
import io.github.ghiloufibg.muninn.store.Keyspace;
import io.github.ghiloufibg.muninn.store.RHash;
import io.github.ghiloufibg.muninn.store.RList;
import io.github.ghiloufibg.muninn.store.RSet;
import io.github.ghiloufibg.muninn.store.RSortedSet;
import io.github.ghiloufibg.muninn.store.RStream;
import io.github.ghiloufibg.muninn.store.RString;
import io.github.ghiloufibg.muninn.store.RedisValue;
import io.github.ghiloufibg.muninn.store.StreamGroup;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Random;
import java.util.TreeMap;

final class Keyspaces {

  static final long NOW = 1_000_000;

  private static final int LARGE = 1_000;

  private Keyspaces() {}

  static Keyspace empty() {
    return new Keyspace(4, EncodingLimits.DEFAULT, () -> Instant.ofEpochMilli(NOW), new Random(1));
  }

  /** Every type in every encoding, with and without expiries, in more than one database. */
  static Keyspace varied() {
    final Keyspace keyspace = empty();
    final Db db = keyspace.db(0);
    db.put(Bytes.of("int"), RString.of(-42));
    db.put(Bytes.of("binary"), RString.of(Bytes.wrap(new byte[] {0, -1, 13, 10})));
    db.put(Bytes.EMPTY, RString.of(Bytes.EMPTY));
    db.put(Bytes.of("big"), RString.of(Bytes.wrap(new byte[600_000])));
    for (final int size : new int[] {3, LARGE}) {
      addCollections(keyspace.db(2), size);
    }
    db.expireAt(Bytes.of("int"), NOW + 5_000);
    keyspace.db(2).expireAt(Bytes.of("hash3"), NOW + 1);
    return keyspace;
  }

  private static void addCollections(final Db db, final int size) {
    final EncodingLimits limits = EncodingLimits.DEFAULT;
    final RList list = new RList(limits);
    final RHash hash = new RHash(limits);
    final RSet integers = new RSet(limits);
    final RSet strings = new RSet(limits);
    final RSortedSet sortedSet = new RSortedSet(limits, new Random(1));
    for (int i = 0; i < size; i++) {
      list.addLast(Bytes.of("v" + i));
      hash.put(Bytes.of("f" + i), Bytes.of("v" + i));
      integers.add(Bytes.of(i));
      strings.add(Bytes.of("m" + i));
      sortedSet.put(Bytes.of("m" + i), i / 7.0);
    }
    sortedSet.put(Bytes.of("top"), Double.POSITIVE_INFINITY);
    db.put(Bytes.of("stream" + size), stream(size));
    db.put(Bytes.of("list" + size), list);
    db.put(Bytes.of("hash" + size), hash);
    db.put(Bytes.of("integers" + size), integers);
    db.put(Bytes.of("strings" + size), strings);
    db.put(Bytes.of("sorted" + size), sortedSet);
  }

  private static RStream stream(final int size) {
    final RStream stream = new RStream();
    for (int i = 1; i <= size; i++) {
      stream.append(new StreamId(i, i), List.of(Bytes.of("f"), Bytes.of(i)));
    }
    stream.remove(new StreamId(2, 2));
    final StreamGroup group = new StreamGroup(new StreamId(size, 0), OptionalLong.of(1));
    for (int i = 1; i <= size; i++) {
      group.assign(new StreamId(i, i), new StreamGroup.Pending(Bytes.of("c" + i % 2), NOW - i, i));
    }
    group.see(Bytes.of("idle"), NOW);
    group.activate(Bytes.of("c1"), NOW - 5);
    stream.addGroup(Bytes.of("g"), group);
    stream.addGroup(Bytes.of("unread"), new StreamGroup(StreamId.MIN, OptionalLong.empty()));
    return stream;
  }

  /** Everything about a stream except how it is laid out. */
  private static String describe(final RStream stream) {
    final StringBuilder text = new StringBuilder();
    text.append(stream.range(StreamId.MIN, StreamId.MAX, Long.MAX_VALUE, false))
        .append(stream.lastId())
        .append(stream.maxDeletedId())
        .append(stream.entriesAdded());
    stream
        .groups()
        .forEach(
            (name, group) -> {
              text.append(name)
                  .append(group.lastDelivered())
                  .append(group.entriesRead())
                  .append(group.pending());
              group
                  .consumers()
                  .forEach(
                      each ->
                          text.append(each)
                              .append(group.lastSeen(each))
                              .append(group.lastActive(each)));
            });
    return text.toString();
  }

  /** Comparable contents of a keyspace: values, encodings and expiries. */
  static Map<String, Object> contents(final Keyspace keyspace) {
    final Map<String, Object> contents = new TreeMap<>();
    for (final Db db : keyspace.databases()) {
      db.forEach(
          (key, value, expiry) ->
              contents.put(
                  db.index() + "/" + key,
                  Map.of(
                      "value", contents(value), "encoding", value.encoding(), "expiry", expiry)));
    }
    return contents;
  }

  private static Object contents(final RedisValue value) {
    return switch (value) {
      case RString string -> string.bytes();
      case RList list -> list.range(0, list.size());
      case RHash hash -> {
        final Map<Bytes, Bytes> fields = new HashMap<>();
        hash.forEach(fields::put);
        yield fields;
      }
      case RStream stream -> describe(stream);
      case RSet set -> new HashSet<>(set.members());
      case RSortedSet set -> set.range(0, set.size());
    };
  }
}
