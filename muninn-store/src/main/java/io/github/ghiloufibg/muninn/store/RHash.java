package io.github.ghiloufibg.muninn.store;

import io.github.ghiloufibg.muninn.core.Bytes;
import java.util.function.BiConsumer;

public final class RHash implements RedisValue {

  private sealed interface Storage {
    Bytes get(Bytes field);

    boolean put(Bytes field, Bytes value);

    boolean remove(Bytes field);

    int size();

    void forEach(BiConsumer<Bytes, Bytes> action);

    long sizeInBytes();

    long scan(long cursor, int count, BiConsumer<Bytes, Bytes> action);
  }

  private final EncodingLimits limits;
  private Storage storage = new Compact();

  public RHash(final EncodingLimits limits) {
    this.limits = limits;
  }

  /** Returns null if the field is absent. */
  public Bytes get(final Bytes field) {
    return storage.get(field);
  }

  public boolean contains(final Bytes field) {
    return get(field) != null;
  }

  /** Returns true if the field is new. */
  public boolean put(final Bytes field, final Bytes value) {
    if (storage instanceof Compact
        && !limits.fitsCompact(1, Math.max(field.length(), value.length()))) {
      convert();
    }
    final boolean added = storage.put(field, value);
    if (storage instanceof Compact && !limits.fitsCompact(size(), 0)) {
      convert();
    }
    return added;
  }

  public boolean remove(final Bytes field) {
    return storage.remove(field);
  }

  public int size() {
    return storage.size();
  }

  public void forEach(final BiConsumer<Bytes, Bytes> action) {
    storage.forEach(action);
  }

  /** Works like {@link Dict#scan}, except that a compact hash is visited all at once. */
  public long scan(final long cursor, final int count, final BiConsumer<Bytes, Bytes> action) {
    return storage.scan(cursor, count, action);
  }

  @Override
  public ValueType type() {
    return ValueType.HASH;
  }

  @Override
  public Encoding encoding() {
    return storage instanceof Compact ? Encoding.LISTPACK : Encoding.HASHTABLE;
  }

  @Override
  public long sizeInBytes() {
    return MemoryEstimates.OBJECT + storage.sizeInBytes();
  }

  @Override
  public boolean isEmpty() {
    return size() == 0;
  }

  private void convert() {
    final Table table = new Table();
    storage.forEach(table::put);
    storage = table;
  }

  /** Fields at even indexes, each followed by its value. */
  private static final class Compact implements Storage {

    private final ListPack pack = new ListPack();

    @Override
    public Bytes get(final Bytes field) {
      final int index = pack.indexOf(field, 2);
      return index < 0 ? null : pack.get(index + 1);
    }

    @Override
    public boolean put(final Bytes field, final Bytes value) {
      final int index = pack.indexOf(field, 2);
      if (index >= 0) {
        pack.set(index + 1, value);
        return false;
      }
      pack.append(field);
      pack.append(value);
      return true;
    }

    @Override
    public boolean remove(final Bytes field) {
      final int index = pack.indexOf(field, 2);
      if (index < 0) {
        return false;
      }
      pack.remove(index + 1);
      pack.remove(index);
      return true;
    }

    @Override
    public int size() {
      return pack.size() / 2;
    }

    @Override
    public void forEach(final BiConsumer<Bytes, Bytes> action) {
      final Bytes[] field = new Bytes[1];
      pack.forEach(
          0,
          pack.size(),
          entry -> {
            if (field[0] == null) {
              field[0] = entry;
            } else {
              action.accept(field[0], entry);
              field[0] = null;
            }
          });
    }

    @Override
    public long sizeInBytes() {
      return pack.sizeInBytes();
    }

    @Override
    public long scan(final long cursor, final int count, final BiConsumer<Bytes, Bytes> action) {
      forEach(action);
      return 0;
    }
  }

  private static final class Table implements Storage {

    private final DictStorage<Bytes> entries = new DictStorage<>(MemoryEstimates::of);

    @Override
    public Bytes get(final Bytes field) {
      return entries.dict().get(field);
    }

    @Override
    public boolean put(final Bytes field, final Bytes value) {
      return entries.put(field, value);
    }

    @Override
    public boolean remove(final Bytes field) {
      return entries.remove(field) != null;
    }

    @Override
    public int size() {
      return entries.dict().size();
    }

    @Override
    public void forEach(final BiConsumer<Bytes, Bytes> action) {
      entries.dict().forEach(action);
    }

    @Override
    public long sizeInBytes() {
      return entries.sizeInBytes();
    }

    @Override
    public long scan(final long cursor, final int count, final BiConsumer<Bytes, Bytes> action) {
      return entries.dict().scan(cursor, count, action);
    }
  }
}
