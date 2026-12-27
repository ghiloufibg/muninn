package io.github.ghiloufibg.muninn.store;

import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.random.RandomGenerator;

/**
 * Ordered members with express lanes. Each link also stores its span, the number of level-0 steps
 * it covers, which makes rank queries O(log n) instead of O(n).
 */
final class SkipList {

  private static final int MAX_LEVEL = 32;
  private static final int PROMOTION_ODDS = 4;

  private static final class Node {
    private final ScoredMember entry;
    private final Node[] next;
    private final int[] span;

    private Node(final ScoredMember entry, final int levels) {
      this.entry = entry;
      this.next = new Node[levels];
      this.span = new int[levels];
    }
  }

  private final RandomGenerator random;
  private final Node head = new Node(null, MAX_LEVEL);
  private int levels = 1;
  private int size;

  SkipList(final RandomGenerator random) {
    this.random = random;
  }

  int size() {
    return size;
  }

  void insert(final ScoredMember entry) {
    final Node[] predecessors = new Node[MAX_LEVEL];
    final int[] ranks = new int[MAX_LEVEL];
    findPredecessors(entry, predecessors, ranks);

    final Node node = new Node(entry, randomLevels());
    for (int level = levels; level < node.next.length; level++) {
      predecessors[level] = head;
      head.span[level] = size;
    }
    levels = Math.max(levels, node.next.length);

    for (int level = 0; level < node.next.length; level++) {
      final Node before = predecessors[level];
      // Level-0 steps between this level's predecessor and the insertion point.
      final int stepsBefore = ranks[0] - ranks[level];
      node.next[level] = before.next[level];
      before.next[level] = node;
      node.span[level] = before.span[level] - stepsBefore;
      before.span[level] = stepsBefore + 1;
    }
    for (int level = node.next.length; level < levels; level++) {
      predecessors[level].span[level]++;
    }
    size++;
  }

  void remove(final ScoredMember entry) {
    final Node[] predecessors = new Node[MAX_LEVEL];
    findPredecessors(entry, predecessors, new int[MAX_LEVEL]);
    final Node node = predecessors[0].next[0];
    for (int level = 0; level < levels; level++) {
      final Node before = predecessors[level];
      if (before.next[level] == node) {
        before.span[level] += node.span[level] - 1;
        before.next[level] = node.next[level];
      } else {
        before.span[level]--;
      }
    }
    while (levels > 1 && head.next[levels - 1] == null) {
      levels--;
    }
    size--;
  }

  /** Counts the leading entries that satisfy a condition no later entry can satisfy again. */
  int countLeading(final Predicate<ScoredMember> condition) {
    Node node = head;
    int rank = 0;
    for (int level = levels - 1; level >= 0; level--) {
      while (node.next[level] != null && condition.test(node.next[level].entry)) {
        rank += node.span[level];
        node = node.next[level];
      }
    }
    return rank;
  }

  void forEach(final int from, final int to, final Consumer<ScoredMember> action) {
    if (from >= to) {
      return;
    }
    Node node = nodeAt(from);
    for (int rank = from; rank < to; rank++) {
      action.accept(node.entry);
      node = node.next[0];
    }
  }

  private Node nodeAt(final int rank) {
    // The head sits one step before rank 0.
    int remaining = rank + 1;
    Node node = head;
    for (int level = levels - 1; level >= 0; level--) {
      while (node.next[level] != null && node.span[level] <= remaining) {
        remaining -= node.span[level];
        node = node.next[level];
      }
    }
    return node;
  }

  private void findPredecessors(
      final ScoredMember entry, final Node[] predecessors, final int[] ranks) {
    Node node = head;
    int rank = 0;
    for (int level = levels - 1; level >= 0; level--) {
      while (node.next[level] != null && node.next[level].entry.compareTo(entry) < 0) {
        rank += node.span[level];
        node = node.next[level];
      }
      predecessors[level] = node;
      ranks[level] = rank;
    }
  }

  // Each extra level is a quarter as likely as the one below: about 1.33 links per node.
  private int randomLevels() {
    int chosen = 1;
    while (chosen < MAX_LEVEL && random.nextInt(PROMOTION_ODDS) == 0) {
      chosen++;
    }
    return chosen;
  }
}
