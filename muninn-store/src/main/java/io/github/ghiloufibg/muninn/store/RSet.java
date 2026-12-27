package io.github.ghiloufibg.muninn.store;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.core.Numbers;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.OptionalLong;
import java.util.function.Consumer;
import java.util.random.RandomGenerator;

public final class RSet implements RedisValue {

  private sealed interface Storage {
    boolean contains(Bytes member);

    boolean add(Bytes member);

    boolean remove(Bytes member);

    int size();

    Bytes random(RandomGenerator random);

    void forEach(Consumer<Bytes> action);

    Encoding encoding();

    long sizeInBytes();

    default long scan(final long cursor, final int count, final Consumer<Bytes> action) {
      forEach(action);
      return 0;
    }
  }

  private final EncodingLimits limits;
  private Storage storage;

  public RSet(final EncodingLimits limits) {
    this.limits = limits;
    this.storage = limits.maxIntSetEntries() > 0 ? new Integers() : new Compact();
  }

  public boolean contains(final Bytes member) {
    return storage.contains(member);
  }

  /** Returns true if the member is new. */
  public boolean add(final Bytes member) {
    if (contains(member)) {
      return false;
    }
    convertIfNeeded(member);
    return storage.add(member);
  }

  public boolean remove(final Bytes member) {
    return storage.remove(member);
  }

  public int size() {
    return storage.size();
  }

  public Bytes random(final RandomGenerator random) {
    return storage.random(random);
  }

  public void forEach(final Consumer<Bytes> action) {
    storage.forEach(action);
  }

  /** Works like {@link Dict#scan}, except that a compact set is visited all at once. */
  public long scan(final long cursor, final int count, final Consumer<Bytes> action) {
    return storage.scan(cursor, count, action);
  }

  public List<Bytes> members() {
    final List<Bytes> members = new ArrayList<>(size());
    forEach(members::add);
    return members;
  }

  @Override
  public ValueType type() {
    return ValueType.SET;
  }

  @Override
  public Encoding encoding() {
    return storage.encoding();
  }

  @Override
  public long sizeInBytes() {
    return MemoryEstimates.OBJECT + storage.sizeInBytes();
  }

  @Override
  public boolean isEmpty() {
    return size() == 0;
  }

  private void convertIfNeeded(final Bytes incoming) {
    final int newSize = size() + 1;
    if (storage instanceof Table) {
      return;
    }
    if (storage instanceof Integers && Numbers.parseLong(incoming).isPresent()) {
      if (newSize > limits.maxIntSetEntries()) {
        convertTo(new Table());
      }
      return;
    }
    final boolean fitsCompact =
        limits.fitsCompact(newSize, Math.max(incoming.length(), longestStoredInteger()));
    if (!fitsCompact) {
      convertTo(new Table());
    } else if (storage instanceof Integers) {
      convertTo(new Compact());
    }
  }

  private int longestStoredInteger() {
    return storage instanceof Integers && size() > 0 ? Long.toString(Long.MIN_VALUE).length() : 0;
  }

  private void convertTo(final Storage replacement) {
    storage.forEach(replacement::add);
    storage = replacement;
  }

  /** Sorted array of longs, searched by bisection. */
  private static final class Integers implements Storage {

    private long[] values = new long[4];
    private int count;

    @Override
    public boolean contains(final Bytes member) {
      return find(member) >= 0;
    }

    @Override
    public boolean add(final Bytes member) {
      final long value = Numbers.parseLong(member).orElseThrow();
      final int insertion = -(Arrays.binarySearch(values, 0, count, value) + 1);
      if (count == values.length) {
        values = Arrays.copyOf(values, count * 2);
      }
      System.arraycopy(values, insertion, values, insertion + 1, count - insertion);
      values[insertion] = value;
      count++;
      return true;
    }

    @Override
    public boolean remove(final Bytes member) {
      final int index = find(member);
      if (index < 0) {
        return false;
      }
      System.arraycopy(values, index + 1, values, index, count - index - 1);
      count--;
      return true;
    }

    @Override
    public int size() {
      return count;
    }

    @Override
    public Bytes random(final RandomGenerator random) {
      return Bytes.of(values[random.nextInt(count)]);
    }

    @Override
    public void forEach(final Consumer<Bytes> action) {
      for (int i = 0; i < count; i++) {
        action.accept(Bytes.of(values[i]));
      }
    }

    @Override
    public Encoding encoding() {
      return Encoding.INTSET;
    }

    @Override
    public long sizeInBytes() {
      return MemoryEstimates.OBJECT
          + MemoryEstimates.ARRAY_HEADER
          + (long) values.length * Long.BYTES;
    }

    private int find(final Bytes member) {
      final OptionalLong value = Numbers.parseLong(member);
      return value.isPresent() ? Arrays.binarySearch(values, 0, count, value.getAsLong()) : -1;
    }
  }

  private static final class Compact implements Storage {

    private final ListPack pack = new ListPack();

    @Override
    public boolean contains(final Bytes member) {
      return pack.indexOf(member, 1) >= 0;
    }

    @Override
    public boolean add(final Bytes member) {
      pack.append(member);
      return true;
    }

    @Override
    public boolean remove(final Bytes member) {
      final int index = pack.indexOf(member, 1);
      if (index < 0) {
        return false;
      }
      pack.remove(index);
      return true;
    }

    @Override
    public int size() {
      return pack.size();
    }

    @Override
    public Bytes random(final RandomGenerator random) {
      return pack.get(random.nextInt(pack.size()));
    }

    @Override
    public void forEach(final Consumer<Bytes> action) {
      pack.forEach(0, pack.size(), action);
    }

    @Override
    public Encoding encoding() {
      return Encoding.LISTPACK;
    }

    @Override
    public long sizeInBytes() {
      return pack.sizeInBytes();
    }
  }

  private static final class Table implements Storage {

    private final DictStorage<Boolean> members = new DictStorage<>(present -> 0);

    @Override
    public boolean contains(final Bytes member) {
      return members.dict().containsKey(member);
    }

    @Override
    public boolean add(final Bytes member) {
      return members.put(member, Boolean.TRUE);
    }

    @Override
    public boolean remove(final Bytes member) {
      return members.remove(member) != null;
    }

    @Override
    public int size() {
      return members.dict().size();
    }

    @Override
    public Bytes random(final RandomGenerator random) {
      return members.dict().randomEntry(random).key();
    }

    @Override
    public void forEach(final Consumer<Bytes> action) {
      members.dict().forEach((member, present) -> action.accept(member));
    }

    @Override
    public Encoding encoding() {
      return Encoding.HASHTABLE;
    }

    @Override
    public long sizeInBytes() {
      return members.sizeInBytes();
    }

    @Override
    public long scan(final long cursor, final int count, final Consumer<Bytes> action) {
      return members.dict().scan(cursor, count, (member, present) -> action.accept(member));
    }
  }
}
