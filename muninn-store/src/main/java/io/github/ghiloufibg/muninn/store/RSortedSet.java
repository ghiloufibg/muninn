package io.github.ghiloufibg.muninn.store;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.core.ScoreRange;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.random.RandomGenerator;

public final class RSortedSet implements RedisValue {

  private sealed interface Storage {
    Double score(Bytes member);

    void insert(ScoredMember entry);

    void remove(ScoredMember entry);

    /** Changes the score of a member. */
    void move(ScoredMember from, ScoredMember to);

    int size();

    int countLeading(Predicate<ScoredMember> condition);

    void forEach(int from, int to, Consumer<ScoredMember> action);

    long sizeInBytes();

    default long scan(final long cursor, final int count, final Consumer<ScoredMember> action) {
      forEach(0, size(), action);
      return 0;
    }
  }

  private final EncodingLimits limits;
  private final RandomGenerator random;
  private Storage storage = new Compact();

  public RSortedSet(final EncodingLimits limits, final RandomGenerator random) {
    this.limits = limits;
    this.random = random;
  }

  public OptionalDouble score(final Bytes member) {
    final Double score = storage.score(member);
    return score == null ? OptionalDouble.empty() : OptionalDouble.of(score);
  }

  /** Adds a member or moves it to a new score. Returns true if the member is new. */
  public boolean put(final Bytes member, final double score) {
    final Double current = storage.score(member);
    // Adding zero turns -0.0 into 0.0, which would otherwise sort as distinct scores.
    final ScoredMember entry = new ScoredMember(member, score + 0.0);
    if (current != null) {
      if (current != entry.score()) {
        storage.move(new ScoredMember(member, current), entry);
      }
      return false;
    }
    if (storage instanceof Compact && !limits.fitsCompact(size() + 1, member.length())) {
      convert();
    }
    storage.insert(entry);
    return true;
  }

  public boolean remove(final Bytes member) {
    final Double score = storage.score(member);
    if (score == null) {
      return false;
    }
    storage.remove(new ScoredMember(member, score));
    return true;
  }

  public int size() {
    return storage.size();
  }

  public OptionalInt rank(final Bytes member) {
    final Double score = storage.score(member);
    if (score == null) {
      return OptionalInt.empty();
    }
    final ScoredMember entry = new ScoredMember(member, score);
    return OptionalInt.of(storage.countLeading(other -> other.compareTo(entry) < 0));
  }

  /** Copies the ranks from {@code from} (inclusive) to {@code to} (exclusive). */
  public List<ScoredMember> range(final int from, final int to) {
    final List<ScoredMember> entries = new ArrayList<>(Math.max(0, to - from));
    storage.forEach(from, to, entries::add);
    return entries;
  }

  /** Works like {@link Dict#scan}, except that a compact set is visited all at once. */
  public long scan(final long cursor, final int count, final Consumer<ScoredMember> action) {
    return storage.scan(cursor, count, action);
  }

  /** First rank whose score is within the range. */
  public int rangeStart(final ScoreRange range) {
    return storage.countLeading(entry -> range.isBefore(entry.score()));
  }

  /** Rank just past the last score within the range. */
  public int rangeEnd(final ScoreRange range) {
    return storage.countLeading(entry -> !range.isAfter(entry.score()));
  }

  @Override
  public ValueType type() {
    return ValueType.SORTED_SET;
  }

  @Override
  public Encoding encoding() {
    return storage instanceof Compact ? Encoding.LISTPACK : Encoding.SKIPLIST;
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
    final Indexed indexed = new Indexed(random);
    storage.forEach(0, size(), indexed::insert);
    storage = indexed;
  }

  /** Members in order at even indexes, each followed by its score as 8 raw bytes. */
  private static final class Compact implements Storage {

    private final ListPack pack = new ListPack();

    @Override
    public Double score(final Bytes member) {
      final int index = pack.indexOf(member, 2);
      return index < 0 ? null : decode(pack.get(index + 1));
    }

    @Override
    public void insert(final ScoredMember entry) {
      final int index = 2 * countLeading(other -> other.compareTo(entry) < 0);
      pack.insert(index, entry.member());
      pack.insert(
          index + 1,
          Bytes.wrap(ByteBuffer.allocate(Double.BYTES).putDouble(entry.score()).array()));
    }

    @Override
    public void remove(final ScoredMember entry) {
      final int index = pack.indexOf(entry.member(), 2);
      pack.remove(index + 1);
      pack.remove(index);
    }

    @Override
    public void move(final ScoredMember from, final ScoredMember to) {
      remove(from);
      insert(to);
    }

    @Override
    public int size() {
      return pack.size() / 2;
    }

    @Override
    public int countLeading(final Predicate<ScoredMember> condition) {
      final int[] matches = new int[1];
      forEach(0, size(), entry -> matches[0] += condition.test(entry) ? 1 : 0);
      return matches[0];
    }

    @Override
    public void forEach(final int from, final int to, final Consumer<ScoredMember> action) {
      final Bytes[] member = new Bytes[1];
      pack.forEach(
          2 * from,
          2 * to,
          entry -> {
            if (member[0] == null) {
              member[0] = entry;
            } else {
              action.accept(new ScoredMember(member[0], decode(entry)));
              member[0] = null;
            }
          });
    }

    @Override
    public long sizeInBytes() {
      return pack.sizeInBytes();
    }

    private static double decode(final Bytes score) {
      return ByteBuffer.wrap(score.array()).getDouble();
    }
  }

  /** Skip list for order plus a hash table for O(1) score lookup. */
  private static final class Indexed implements Storage {

    // A share of a block that is about two thirds full, plus the boxed score.
    private static final int SKIP_LIST_ENTRY = 45;

    private final SkipList order;
    private final DictStorage<Double> scores = new DictStorage<>(score -> SKIP_LIST_ENTRY);

    private Indexed(final RandomGenerator random) {
      this.order = new SkipList(random);
    }

    @Override
    public Double score(final Bytes member) {
      return scores.dict().get(member);
    }

    @Override
    public void insert(final ScoredMember entry) {
      order.insert(entry);
      scores.put(entry.member(), entry.score());
    }

    @Override
    public void remove(final ScoredMember entry) {
      order.remove(entry);
      scores.remove(entry.member());
    }

    @Override
    public void move(final ScoredMember from, final ScoredMember to) {
      order.remove(from);
      order.insert(to);
      scores.put(to.member(), to.score());
    }

    @Override
    public int size() {
      return order.size();
    }

    @Override
    public int countLeading(final Predicate<ScoredMember> condition) {
      return order.countLeading(condition);
    }

    @Override
    public void forEach(final int from, final int to, final Consumer<ScoredMember> action) {
      order.forEach(from, to, action);
    }

    @Override
    public long sizeInBytes() {
      return scores.sizeInBytes();
    }

    @Override
    public long scan(final long cursor, final int count, final Consumer<ScoredMember> action) {
      return scores
          .dict()
          .scan(cursor, count, (member, score) -> action.accept(new ScoredMember(member, score)));
    }
  }
}
