package io.github.ghiloufibg.muninn.store;

import io.github.ghiloufibg.muninn.core.Bytes;
import java.util.function.BiConsumer;
import java.util.random.RandomGenerator;

/**
 * Chained hash table that resizes incrementally: every operation migrates a few buckets, so no
 * single command pays for moving the whole table.
 */
public final class Dict<V> {

  private static final int INITIAL_CAPACITY = 16;
  private static final int MAX_CAPACITY = 1 << 30;
  private static final int SHRINK_FACTOR = 8;
  private static final int BUCKETS_PER_STEP = 16;
  private static final long EMPTY_BUCKETS_PER_ENTRY = 10;

  public record Entry<V>(Bytes key, V value) {}

  private static final class Node<V> {
    private final Bytes key;
    private V value;
    private Node<V> next;

    private Node(final Bytes key, final V value, final Node<V> next) {
      this.key = key;
      this.value = value;
      this.next = next;
    }
  }

  private Node<V>[] table = newTable(INITIAL_CAPACITY);
  private Node<V>[] target;
  private int migrated;
  private int size;

  public int size() {
    return size;
  }

  public boolean isEmpty() {
    return size == 0;
  }

  public V get(final Bytes key) {
    migrateStep();
    final Node<V> node = findNode(key);
    return node == null ? null : node.value;
  }

  public boolean containsKey(final Bytes key) {
    return get(key) != null;
  }

  /** Returns the previous value, or null if the key is new. */
  public V put(final Bytes key, final V value) {
    migrateStep();
    final Node<V> existing = findNode(key);
    if (existing != null) {
      final V previous = existing.value;
      existing.value = value;
      return previous;
    }
    final Node<V>[] destination = isRehashing() ? target : table;
    final int bucket = bucketOf(key, destination);
    destination[bucket] = new Node<>(key, value, destination[bucket]);
    size++;
    resizeIfNeeded();
    return null;
  }

  /** Returns the removed value, or null if the key was absent. */
  public V remove(final Bytes key) {
    migrateStep();
    V removed = removeFrom(table, key);
    if (removed == null && isRehashing()) {
      removed = removeFrom(target, key);
    }
    if (removed != null) {
      size--;
      resizeIfNeeded();
    }
    return removed;
  }

  /**
   * Picks a random bucket, then a random node of its chain. Slightly favours keys in short chains,
   * which is good enough for sampling and needs no extra index.
   */
  public Entry<V> randomEntry(final RandomGenerator random) {
    if (size == 0) {
      return null;
    }
    migrateStep();
    Node<V> head = null;
    while (head == null) {
      head = randomBucket(random);
    }
    int length = 0;
    for (Node<V> node = head; node != null; node = node.next) {
      length++;
    }
    Node<V> chosen = head;
    for (int skip = random.nextInt(length); skip > 0; skip--) {
      chosen = chosen.next;
    }
    return new Entry<>(chosen.key, chosen.value);
  }

  /**
   * Visits roughly {@code count} entries and returns the cursor to continue with, or zero at the
   * end. Entries present from the first call to the last are visited at least once, even if the
   * table is resized in between. The action must not modify this table.
   *
   * <p>The cursor counts through the buckets with its bits reversed. Doubling a table splits each
   * bucket in two that differ only in a higher bit, so buckets that were visited stay visited.
   */
  public long scan(final long cursor, final int count, final BiConsumer<Bytes, V> action) {
    final long maxBuckets = EMPTY_BUCKETS_PER_ENTRY * count;
    final int[] visited = new int[1];
    final BiConsumer<Bytes, V> counting =
        (key, value) -> {
          visited[0]++;
          action.accept(key, value);
        };
    long next = cursor;
    long buckets = 0;
    do {
      next = scanBucket(next, counting);
      buckets++;
    } while (next != 0 && visited[0] < count && buckets < maxBuckets);
    return next;
  }

  private long scanBucket(final long cursor, final BiConsumer<Bytes, V> action) {
    if (!isRehashing()) {
      visitChain(table[(int) (cursor & (table.length - 1))], action);
      return nextCursor(cursor, table.length - 1);
    }
    final boolean growing = table.length < target.length;
    final Node<V>[] small = growing ? table : target;
    final Node<V>[] large = growing ? target : table;
    final int smallMask = small.length - 1;
    final int largeMask = large.length - 1;
    visitChain(small[(int) (cursor & smallMask)], action);
    // Covers every bucket of the larger table that the smaller table's bucket corresponds to.
    long next = cursor;
    do {
      visitChain(large[(int) (next & largeMask)], action);
      next = nextCursor(next, largeMask);
    } while ((next & (smallMask ^ largeMask)) != 0);
    return next;
  }

  private static long nextCursor(final long cursor, final int mask) {
    return Long.reverse(Long.reverse(cursor | ~(long) mask) + 1);
  }

  private static <V> void visitChain(final Node<V> head, final BiConsumer<Bytes, V> action) {
    for (Node<V> node = head; node != null; node = node.next) {
      action.accept(node.key, node.value);
    }
  }

  /** The action must not modify this table. */
  public void forEach(final BiConsumer<Bytes, V> action) {
    forEachIn(table, action);
    if (isRehashing()) {
      forEachIn(target, action);
    }
  }

  public void clear() {
    table = newTable(INITIAL_CAPACITY);
    target = null;
    migrated = 0;
    size = 0;
  }

  boolean isRehashing() {
    return target != null;
  }

  int capacity() {
    return isRehashing() ? target.length : table.length;
  }

  private Node<V> findNode(final Bytes key) {
    final Node<V> found = findIn(table, key);
    return found == null && isRehashing() ? findIn(target, key) : found;
  }

  private Node<V> randomBucket(final RandomGenerator random) {
    if (!isRehashing()) {
      return table[random.nextInt(table.length)];
    }
    // Buckets below `migrated` are known to be empty, so they are left out of the draw.
    final int remaining = table.length - migrated;
    final long slot = random.nextLong((long) remaining + target.length);
    return slot < remaining ? table[migrated + (int) slot] : target[(int) (slot - remaining)];
  }

  private void resizeIfNeeded() {
    if (isRehashing()) {
      return;
    }
    if (size > table.length && table.length < MAX_CAPACITY) {
      target = newTable(table.length * 2);
    } else if (table.length > INITIAL_CAPACITY && size < table.length / SHRINK_FACTOR) {
      target = newTable(Math.max(INITIAL_CAPACITY, Integer.highestOneBit(Math.max(1, size)) * 2));
    }
  }

  private void migrateStep() {
    if (!isRehashing()) {
      return;
    }
    final int end = Math.min(table.length, migrated + BUCKETS_PER_STEP);
    while (migrated < end) {
      migrateBucket(migrated++);
    }
    if (migrated == table.length) {
      table = target;
      target = null;
      migrated = 0;
      resizeIfNeeded();
    }
  }

  private void migrateBucket(final int bucket) {
    Node<V> node = table[bucket];
    table[bucket] = null;
    while (node != null) {
      final Node<V> next = node.next;
      final int destination = bucketOf(node.key, target);
      node.next = target[destination];
      target[destination] = node;
      node = next;
    }
  }

  private static <V> Node<V> findIn(final Node<V>[] buckets, final Bytes key) {
    Node<V> node = buckets[bucketOf(key, buckets)];
    while (node != null && !node.key.equals(key)) {
      node = node.next;
    }
    return node;
  }

  private static <V> V removeFrom(final Node<V>[] buckets, final Bytes key) {
    final int bucket = bucketOf(key, buckets);
    Node<V> previous = null;
    for (Node<V> node = buckets[bucket]; node != null; node = node.next) {
      if (node.key.equals(key)) {
        if (previous == null) {
          buckets[bucket] = node.next;
        } else {
          previous.next = node.next;
        }
        return node.value;
      }
      previous = node;
    }
    return null;
  }

  private static <V> void forEachIn(final Node<V>[] buckets, final BiConsumer<Bytes, V> action) {
    for (final Node<V> head : buckets) {
      visitChain(head, action);
    }
  }

  private static int bucketOf(final Bytes key, final Object[] buckets) {
    return key.hashCode() & (buckets.length - 1);
  }

  @SuppressWarnings("unchecked")
  private static <V> Node<V>[] newTable(final int capacity) {
    return (Node<V>[]) new Node<?>[capacity];
  }
}
