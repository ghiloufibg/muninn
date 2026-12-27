package io.github.ghiloufibg.muninn.persistence;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.core.exception.MuninnPersistenceException;
import io.github.ghiloufibg.muninn.store.Db;
import io.github.ghiloufibg.muninn.store.Keyspace;
import io.github.ghiloufibg.muninn.store.RHash;
import io.github.ghiloufibg.muninn.store.RList;
import io.github.ghiloufibg.muninn.store.RSet;
import io.github.ghiloufibg.muninn.store.RSortedSet;
import io.github.ghiloufibg.muninn.store.RString;
import io.github.ghiloufibg.muninn.store.RedisValue;
import java.io.DataInputStream;
import java.io.IOException;
import java.util.Arrays;

/** Decodes the body of a snapshot whose checksum has already been verified. */
final class SnapshotReader {

  private static final int MAX_SIZE_SHIFT = 28;

  private final DataInputStream input;
  private final long bodyLength;
  private final Keyspace keyspace;

  SnapshotReader(final DataInputStream input, final long bodyLength, final Keyspace keyspace) {
    this.input = input;
    this.bodyLength = bodyLength;
    this.keyspace = keyspace;
  }

  void read() throws IOException {
    readHeader();
    Db db = null;
    int marker = input.readUnsignedByte();
    while (marker != SnapshotFormat.END) {
      if (marker == SnapshotFormat.DATABASE) {
        db = selectDatabase();
      } else if (db == null) {
        throw new MuninnPersistenceException("snapshot entry appears before any database");
      } else {
        readEntry(db, marker);
      }
      marker = input.readUnsignedByte();
    }
  }

  private void readHeader() throws IOException {
    final byte[] magic = new byte[SnapshotFormat.MAGIC.length];
    input.readFully(magic);
    if (!Arrays.equals(magic, SnapshotFormat.MAGIC)) {
      throw new MuninnPersistenceException("not a Muninn snapshot");
    }
    final int version = input.readUnsignedByte();
    if (version != SnapshotFormat.VERSION) {
      throw new MuninnPersistenceException("unsupported snapshot version " + version);
    }
  }

  private Db selectDatabase() throws IOException {
    final int index = readSize();
    if (index >= keyspace.databases().size()) {
      throw new MuninnPersistenceException(
          "snapshot uses database " + index + " but the server has fewer databases");
    }
    return keyspace.db(index);
  }

  private void readEntry(final Db db, final int marker) throws IOException {
    final boolean hasExpiry = (marker & SnapshotFormat.EXPIRY_FLAG) != 0;
    final long expiry = hasExpiry ? input.readLong() : 0;
    final Bytes key = readBytes();
    db.put(key, readValue(marker & ~SnapshotFormat.EXPIRY_FLAG));
    if (hasExpiry) {
      db.expireAt(key, expiry);
    }
  }

  private RedisValue readValue(final int type) throws IOException {
    return switch (type) {
      case SnapshotFormat.TYPE_STRING -> RString.of(readBytes());
      case SnapshotFormat.TYPE_LIST -> {
        final RList list = new RList(keyspace.encodingLimits());
        for (int remaining = readSize(); remaining > 0; remaining--) {
          list.addLast(readBytes());
        }
        yield list;
      }
      case SnapshotFormat.TYPE_HASH -> {
        final RHash hash = new RHash(keyspace.encodingLimits());
        for (int remaining = readSize(); remaining > 0; remaining--) {
          hash.put(readBytes(), readBytes());
        }
        yield hash;
      }
      case SnapshotFormat.TYPE_SET -> {
        final RSet set = new RSet(keyspace.encodingLimits());
        for (int remaining = readSize(); remaining > 0; remaining--) {
          set.add(readBytes());
        }
        yield set;
      }
      case SnapshotFormat.TYPE_SORTED_SET -> {
        final RSortedSet set = new RSortedSet(keyspace.encodingLimits(), keyspace.random());
        for (int remaining = readSize(); remaining > 0; remaining--) {
          set.put(readBytes(), Double.longBitsToDouble(input.readLong()));
        }
        yield set;
      }
      default -> throw new MuninnPersistenceException("unknown snapshot entry type " + type);
    };
  }

  private Bytes readBytes() throws IOException {
    final int length = readSize();
    if (length > bodyLength) {
      throw new MuninnPersistenceException("snapshot announces more data than the file holds");
    }
    final byte[] data = new byte[length];
    input.readFully(data);
    return Bytes.wrap(data);
  }

  private int readSize() throws IOException {
    int size = 0;
    for (int shift = 0; shift <= MAX_SIZE_SHIFT; shift += 7) {
      final int current = input.readUnsignedByte();
      size |= (current & 0x7f) << shift;
      if (current <= 0x7f && size >= 0) {
        return size;
      }
    }
    throw new MuninnPersistenceException("snapshot contains an invalid size");
  }
}
