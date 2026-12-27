package io.github.ghiloufibg.muninn.store;

import io.github.ghiloufibg.muninn.core.Bytes;
import java.util.Arrays;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.random.RandomGenerator;

/**
 * Ordered members with express lanes. Each link also stores its span, the number of entries it
 * skips, which makes rank queries O(log n) instead of O(n).
 *
 * <p>Large lists spend their time waiting for memory, once per node visited. Nodes therefore hold a
 * sorted block of entries rather than a single one, so that there are far fewer of them.
 */
final class SkipList {

  static final int BLOCK_CAPACITY = 64;

  private static final int MAX_LEVEL = 32;
  private static final int PROMOTION_ODDS = 4;

  /** The span at each level counts from this block's first entry to the next block's first. */
  private static final class Block {
    private final double[] scores;
    private final Bytes[] members;
    private final Block[] next;
    private final int[] span;
    private int count;

    private Block(final int capacity, final int levels) {
      this.scores = new double[capacity];
      this.members = new Bytes[capacity];
      this.next = new Block[levels];
      this.span = new int[levels];
    }

    private int levels() {
      return next.length;
    }

    private ScoredMember entry(final int index) {
      return new ScoredMember(members[index], scores[index]);
    }

    private int compare(final int index, final ScoredMember entry) {
      return ScoredMember.compare(scores[index], members[index], entry.score(), entry.member());
    }

    private int countBefore(final ScoredMember entry) {
      int low = 0;
      int high = count;
      while (low < high) {
        final int middle = (low + high) >>> 1;
        if (compare(middle, entry) < 0) {
          low = middle + 1;
        } else {
          high = middle;
        }
      }
      return low;
    }

    private void insert(final int index, final ScoredMember entry) {
      System.arraycopy(scores, index, scores, index + 1, count - index);
      System.arraycopy(members, index, members, index + 1, count - index);
      scores[index] = entry.score();
      members[index] = entry.member();
      count++;
    }

    private void remove(final int index) {
      System.arraycopy(scores, index + 1, scores, index, count - index - 1);
      System.arraycopy(members, index + 1, members, index, count - index - 1);
      members[--count] = null;
    }

    /** Moves the entries from an index onwards to the end of another block. */
    private void moveTo(final Block target, final int from) {
      System.arraycopy(scores, from, target.scores, target.count, count - from);
      System.arraycopy(members, from, target.members, target.count, count - from);
      target.count += count - from;
      Arrays.fill(members, from, count, null);
      count = from;
    }
  }

  /** The last block at or before a position on every level, with the rank each one starts at. */
  private static final class Path {
    private final Block[] blocks;
    private final int[] ranks;

    private Path(final int levels) {
      this.blocks = new Block[levels];
      this.ranks = new int[levels];
    }

    private Block block() {
      return blocks[0];
    }

    private void adjustSpans(final int delta) {
      for (int level = 0; level < blocks.length; level++) {
        blocks[level].span[level] += delta;
      }
    }
  }

  private final RandomGenerator random;
  private final Block head = new Block(0, MAX_LEVEL);
  private int levels = 1;
  private int size;

  SkipList(final RandomGenerator random) {
    this.random = random;
  }

  int size() {
    return size;
  }

  void insert(final ScoredMember entry) {
    if (size == 0) {
      insertFirst(entry);
      return;
    }
    Path path = pathToInsert(entry);
    if (path.block().count == BLOCK_CAPACITY) {
      split(path, entry);
      path = pathToInsert(entry);
    }
    final Block block = path.block();
    block.insert(block.countBefore(entry), entry);
    path.adjustSpans(1);
    size++;
  }

  private void insertFirst(final ScoredMember entry) {
    final Path path = findPath(entry, true);
    final Block block = new Block(BLOCK_CAPACITY, randomLevels());
    block.insert(0, entry);
    path.adjustSpans(1);
    size++;
    insertBlockAfter(path, block, 0);
  }

  /** The entry must be present. */
  void remove(final ScoredMember entry) {
    final Path path = findPath(entry, true);
    final Block block = path.block();
    // Searching for the block's predecessors compares its first entry, so it has to come first.
    final Path pathBefore = block.count == 1 ? findPath(entry, false) : path;
    block.remove(block.countBefore(entry));
    path.adjustSpans(-1);
    if (block.count == 0) {
      unlinkAfter(pathBefore, block);
    } else {
      mergeWithNext(path);
    }
    size--;
  }

  /** Counts the leading entries that satisfy a condition no later entry can satisfy again. */
  int countLeading(final Predicate<ScoredMember> condition) {
    Block block = head;
    int rank = 0;
    for (int level = levels - 1; level >= 0; level--) {
      while (block.next[level] != null && condition.test(block.next[level].entry(0))) {
        rank += block.span[level];
        block = block.next[level];
      }
    }
    int low = 0;
    int high = block.count;
    while (low < high) {
      final int middle = (low + high) >>> 1;
      if (condition.test(block.entry(middle))) {
        low = middle + 1;
      } else {
        high = middle;
      }
    }
    return rank + low;
  }

  void forEach(final int from, final int to, final Consumer<ScoredMember> action) {
    Block block = head;
    int skipped = 0;
    for (int level = levels - 1; level >= 0; level--) {
      while (block.next[level] != null && skipped + block.span[level] <= from) {
        skipped += block.span[level];
        block = block.next[level];
      }
    }
    int index = from - skipped;
    for (int rank = from; rank < to; rank++) {
      if (index == block.count) {
        block = block.next[0];
        index = 0;
      }
      action.accept(block.entry(index++));
    }
  }

  /** Finds the last block that starts before an entry, or also with it if inclusive. */
  private Path findPath(final ScoredMember entry, final boolean inclusive) {
    final Path path = new Path(levels);
    final int limit = inclusive ? 1 : 0;
    Block block = head;
    int rank = 0;
    for (int level = levels - 1; level >= 0; level--) {
      while (block.next[level] != null && block.next[level].compare(0, entry) < limit) {
        rank += block.span[level];
        block = block.next[level];
      }
      path.blocks[level] = block;
      path.ranks[level] = rank;
    }
    return path;
  }

  private Path pathToInsert(final ScoredMember entry) {
    final Path path = findPath(entry, true);
    if (path.block() == head) {
      // The head holds no entries, so a new smallest entry goes into the first block.
      final Block first = head.next[0];
      Arrays.fill(path.blocks, 0, first.levels(), first);
    }
    return path;
  }

  private void split(final Path path, final ScoredMember entry) {
    final Block full = path.block();
    // Entries that arrive in order would otherwise leave a trail of half-empty blocks.
    final boolean appending = full.next[0] == null && full.compare(full.count - 1, entry) < 0;
    final int kept = appending ? BLOCK_CAPACITY - 1 : BLOCK_CAPACITY / 2;
    final Block rest = new Block(BLOCK_CAPACITY, randomLevels());
    full.moveTo(rest, kept);
    insertBlockAfter(path, rest, path.ranks[0] + kept);
  }

  /** Links a block that starts at the given rank. Its entries must already count in the spans. */
  private void insertBlockAfter(final Path path, final Block block, final int rank) {
    while (levels < block.levels()) {
      head.span[levels++] = size;
    }
    for (int level = 0; level < block.levels(); level++) {
      final boolean isNewLevel = level >= path.blocks.length;
      final Block before = isNewLevel ? head : path.blocks[level];
      final int distance = rank - (isNewLevel ? 0 : path.ranks[level]);
      block.next[level] = before.next[level];
      block.span[level] = before.span[level] - distance;
      before.next[level] = block;
      before.span[level] = distance;
    }
  }

  private void mergeWithNext(final Path path) {
    final Block block = path.block();
    final Block next = block.next[0];
    if (next == null
        || block.count > BLOCK_CAPACITY / 4
        || block.count + next.count > BLOCK_CAPACITY / 2) {
      return;
    }
    next.moveTo(block, 0);
    unlinkAfter(path, next);
  }

  /** Unlinks a block. Its entries stay counted in the spans of the blocks before it. */
  private void unlinkAfter(final Path path, final Block block) {
    for (int level = 0; level < block.levels(); level++) {
      final Block before = path.blocks[level];
      before.next[level] = block.next[level];
      before.span[level] += block.span[level];
    }
    while (levels > 1 && head.next[levels - 1] == null) {
      levels--;
    }
  }

  // Each extra level is a quarter as likely as the one below: about 1.33 links per block.
  private int randomLevels() {
    int chosen = 1;
    while (chosen < MAX_LEVEL && random.nextInt(PROMOTION_ODDS) == 0) {
      chosen++;
    }
    return chosen;
  }
}
