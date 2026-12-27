package io.github.ghiloufibg.muninn.store;

import io.github.ghiloufibg.muninn.core.Bytes;
import java.util.function.Consumer;

/** Doubly linked list of packs: constant-time ends without a node object per element. */
final class QuickList implements Sequence {

  private static final int MAX_NODE_ENTRIES = 128;
  private static final int MAX_NODE_BYTES = 8 * 1024;
  private static final int NODE_OVERHEAD = 32;

  private static final class Node {
    private final ListPack pack;
    private Node previous;
    private Node next;

    private Node(final ListPack pack) {
      this.pack = pack;
    }

    // An oversized value is still accepted by an empty node, which it then has to itself.
    private boolean hasRoomFor(final Bytes value) {
      return pack.size() == 0
          || pack.size() < MAX_NODE_ENTRIES
              && (long) pack.usedBytes() + value.length() <= MAX_NODE_BYTES;
    }
  }

  private record Position(Node node, int offset) {}

  private Node head = new Node(new ListPack());
  private Node tail = head;
  private int size;
  private long bytes = nodeBytes(head);

  @Override
  public int size() {
    return size;
  }

  @Override
  public Bytes get(final int index) {
    final Position position = locate(index);
    return position.node.pack.get(position.offset);
  }

  @Override
  public void insert(final int index, final Bytes value) {
    final Position position = index == size ? new Position(tail, tail.pack.size()) : locate(index);
    final Node node = position.node;
    if (node.hasRoomFor(value)) {
      insertInto(node, position.offset, value);
    } else if (position.offset == 0) {
      insertInto(linkAfter(node.previous, new ListPack()), 0, value);
    } else {
      splitForInsert(node, position.offset, value);
    }
    size++;
  }

  @Override
  public void set(final int index, final Bytes value) {
    final Position position = locate(index);
    bytes -= nodeBytes(position.node);
    position.node.pack.set(position.offset, value);
    bytes += nodeBytes(position.node);
  }

  @Override
  public Bytes remove(final int index) {
    final Position position = locate(index);
    final Node node = position.node;
    bytes -= nodeBytes(node);
    final Bytes removed = node.pack.remove(position.offset);
    size--;
    if (node.pack.size() == 0 && head != tail) {
      unlink(node);
    } else {
      bytes += nodeBytes(node);
    }
    return removed;
  }

  @Override
  public void forEach(final int from, final int to, final Consumer<Bytes> action) {
    if (from >= to) {
      return;
    }
    final Position start = locate(from);
    Node node = start.node;
    int offset = start.offset;
    int remaining = to - from;
    while (remaining > 0) {
      final int end = Math.min(node.pack.size(), offset + remaining);
      node.pack.forEach(offset, end, action);
      remaining -= end - offset;
      offset = 0;
      node = node.next;
    }
  }

  @Override
  public long sizeInBytes() {
    return MemoryEstimates.OBJECT + bytes;
  }

  private void splitForInsert(final Node node, final int offset, final Bytes value) {
    if (offset < node.pack.size()) {
      bytes -= nodeBytes(node);
      final ListPack rest = node.pack.splitOff(offset);
      bytes += nodeBytes(node);
      linkAfter(node, rest);
    }
    insertInto(linkAfter(node, new ListPack()), 0, value);
  }

  private void insertInto(final Node node, final int offset, final Bytes value) {
    bytes -= nodeBytes(node);
    node.pack.insert(offset, value);
    bytes += nodeBytes(node);
  }

  private Position locate(final int index) {
    if (index < size / 2) {
      Node node = head;
      int offset = index;
      while (offset >= node.pack.size()) {
        offset -= node.pack.size();
        node = node.next;
      }
      return new Position(node, offset);
    }
    Node node = tail;
    int nodeStart = size - node.pack.size();
    while (index < nodeStart) {
      node = node.previous;
      nodeStart -= node.pack.size();
    }
    return new Position(node, index - nodeStart);
  }

  private Node linkAfter(final Node previous, final ListPack pack) {
    final Node node = new Node(pack);
    final Node next = previous == null ? head : previous.next;
    node.previous = previous;
    node.next = next;
    if (previous == null) {
      head = node;
    } else {
      previous.next = node;
    }
    if (next == null) {
      tail = node;
    } else {
      next.previous = node;
    }
    bytes += nodeBytes(node);
    return node;
  }

  private void unlink(final Node node) {
    if (node.previous == null) {
      head = node.next;
    } else {
      node.previous.next = node.next;
    }
    if (node.next == null) {
      tail = node.previous;
    } else {
      node.next.previous = node.previous;
    }
  }

  private static long nodeBytes(final Node node) {
    return NODE_OVERHEAD + node.pack.sizeInBytes();
  }
}
