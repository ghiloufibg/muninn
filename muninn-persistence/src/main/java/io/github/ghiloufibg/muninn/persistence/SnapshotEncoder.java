package io.github.ghiloufibg.muninn.persistence;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.store.Db;
import io.github.ghiloufibg.muninn.store.Keyspace;
import io.github.ghiloufibg.muninn.store.RHash;
import io.github.ghiloufibg.muninn.store.RList;
import io.github.ghiloufibg.muninn.store.RSet;
import io.github.ghiloufibg.muninn.store.RSortedSet;
import io.github.ghiloufibg.muninn.store.RString;
import io.github.ghiloufibg.muninn.store.RedisValue;
import io.github.ghiloufibg.muninn.store.ScoredMember;
import java.nio.ByteBuffer;
import java.util.OptionalLong;

/**
 * Captures the keyspace in memory. It runs on the execution thread, which makes the result a
 * consistent point in time; writing it to disk can then happen elsewhere.
 */
public final class SnapshotEncoder {

  private final ChunkedBuffer output = new ChunkedBuffer();

  private SnapshotEncoder() {}

  public static ChunkedBuffer encode(final Keyspace keyspace) {
    final SnapshotEncoder encoder = new SnapshotEncoder();
    encoder.output.write(SnapshotFormat.MAGIC, 0, SnapshotFormat.MAGIC.length);
    encoder.output.write(SnapshotFormat.VERSION);
    keyspace.databases().stream().filter(db -> db.size() > 0).forEach(encoder::writeDatabase);
    encoder.output.write(SnapshotFormat.END);
    return encoder.output;
  }

  private void writeDatabase(final Db db) {
    output.write(SnapshotFormat.DATABASE);
    writeSize(db.index());
    db.forEach(this::writeEntry);
  }

  private void writeEntry(final Bytes key, final RedisValue value, final OptionalLong expiry) {
    output.write(typeOf(value) | (expiry.isPresent() ? SnapshotFormat.EXPIRY_FLAG : 0));
    if (expiry.isPresent()) {
      writeLong(expiry.getAsLong());
    }
    writeBytes(key);
    switch (value) {
      case RString string -> writeBytes(string.bytes());
      case RList list -> {
        writeSize(list.size());
        list.range(0, list.size()).forEach(this::writeBytes);
      }
      case RHash hash -> {
        writeSize(hash.size());
        hash.forEach(
            (field, fieldValue) -> {
              writeBytes(field);
              writeBytes(fieldValue);
            });
      }
      case RSet set -> {
        writeSize(set.size());
        set.forEach(this::writeBytes);
      }
      case RSortedSet sortedSet -> {
        writeSize(sortedSet.size());
        for (final ScoredMember entry : sortedSet.range(0, sortedSet.size())) {
          writeBytes(entry.member());
          writeLong(Double.doubleToRawLongBits(entry.score()));
        }
      }
    }
  }

  private static int typeOf(final RedisValue value) {
    return switch (value.type()) {
      case STRING -> SnapshotFormat.TYPE_STRING;
      case LIST -> SnapshotFormat.TYPE_LIST;
      case HASH -> SnapshotFormat.TYPE_HASH;
      case SET -> SnapshotFormat.TYPE_SET;
      case SORTED_SET -> SnapshotFormat.TYPE_SORTED_SET;
    };
  }

  private void writeBytes(final Bytes value) {
    writeSize(value.length());
    output.write(value.array(), 0, value.length());
  }

  private void writeSize(final int size) {
    int rest = size;
    while (rest > 0x7f) {
      output.write(rest & 0x7f | 0x80);
      rest >>>= 7;
    }
    output.write(rest);
  }

  private void writeLong(final long value) {
    output.write(ByteBuffer.allocate(Long.BYTES).putLong(value).array(), 0, Long.BYTES);
  }
}
