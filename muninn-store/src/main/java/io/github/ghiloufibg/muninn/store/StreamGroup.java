package io.github.ghiloufibg.muninn.store;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.core.StreamId;
import java.util.Collections;
import java.util.NavigableMap;
import java.util.NavigableSet;
import java.util.OptionalLong;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.TreeSet;

/** Consumers that share the entries of a stream, and what each has not acknowledged yet. */
public final class StreamGroup {

  /** The time of something that has not happened yet. */
  public static final long NEVER = -1;

  private static final int PENDING_BYTES = 200;
  private static final int CONSUMER_BYTES = 150;

  /** An entry that was delivered to a consumer but not acknowledged. */
  public record Pending(Bytes consumer, long deliveredAt, long deliveries) {}

  private static final class Consumer {
    private final NavigableSet<StreamId> pending = new TreeSet<>();
    private long lastSeen;
    private long lastActive = NEVER;
  }

  private final NavigableMap<StreamId, Pending> pending = new TreeMap<>();
  private final SortedMap<Bytes, Consumer> consumers = new TreeMap<>();
  private StreamId lastDelivered;
  private OptionalLong entriesRead;
  private long consumerBytes;

  public StreamGroup(final StreamId lastDelivered, final OptionalLong entriesRead) {
    this.lastDelivered = lastDelivered;
    this.entriesRead = entriesRead;
  }

  public StreamId lastDelivered() {
    return lastDelivered;
  }

  /** How many entries of the stream were delivered in total, if that can be told. */
  public OptionalLong entriesRead() {
    return entriesRead;
  }

  public void moveTo(final StreamId id, final OptionalLong newEntriesRead) {
    lastDelivered = id;
    entriesRead = newEntriesRead;
  }

  public NavigableMap<StreamId, Pending> pending() {
    return Collections.unmodifiableNavigableMap(pending);
  }

  public NavigableSet<StreamId> pendingOf(final Bytes consumer) {
    final Consumer found = consumers.get(consumer);
    return found == null
        ? Collections.emptyNavigableSet()
        : Collections.unmodifiableNavigableSet(found.pending);
  }

  public Iterable<Bytes> consumers() {
    return Collections.unmodifiableSet(consumers.keySet());
  }

  public boolean hasConsumer(final Bytes name) {
    return consumers.containsKey(name);
  }

  public int consumerCount() {
    return consumers.size();
  }

  public long lastSeen(final Bytes consumer) {
    return consumers.get(consumer).lastSeen;
  }

  /** When the consumer last received something, or {@link #NEVER}. */
  public long lastActive(final Bytes consumer) {
    return consumers.get(consumer).lastActive;
  }

  public void activate(final Bytes consumer, final long now) {
    consumer(consumer).lastActive = now;
  }

  /** Records a sign of life, and returns true if the consumer is new. */
  public boolean see(final Bytes name, final long now) {
    final boolean isNew = !consumers.containsKey(name);
    consumer(name).lastSeen = now;
    return isNew;
  }

  /** Returns how many unacknowledged entries are forgotten along with the consumer. */
  public int removeConsumer(final Bytes name) {
    final Consumer removed = consumers.remove(name);
    if (removed == null) {
      return 0;
    }
    consumerBytes -= CONSUMER_BYTES + name.length();
    removed.pending.forEach(pending::remove);
    return removed.pending.size();
  }

  /** Makes a consumer responsible for an entry, in place of any other. */
  public void assign(final StreamId id, final Pending delivery) {
    final Pending previous = pending.put(id, delivery);
    if (previous != null && !previous.consumer().equals(delivery.consumer())) {
      consumer(previous.consumer()).pending.remove(id);
    }
    consumer(delivery.consumer()).pending.add(id);
  }

  /** Returns whether the entry was pending. */
  public boolean acknowledge(final StreamId id) {
    final Pending previous = pending.remove(id);
    if (previous == null) {
      return false;
    }
    consumer(previous.consumer()).pending.remove(id);
    return true;
  }

  StreamGroup copy() {
    final StreamGroup copy = new StreamGroup(lastDelivered, entriesRead);
    consumers.forEach(
        (name, consumer) -> {
          copy.see(name, consumer.lastSeen);
          copy.activate(name, consumer.lastActive);
        });
    pending.forEach(copy::assign);
    return copy;
  }

  long sizeInBytes() {
    return MemoryEstimates.OBJECT + consumerBytes + (long) pending.size() * PENDING_BYTES;
  }

  private Consumer consumer(final Bytes name) {
    return consumers.computeIfAbsent(
        name,
        _ -> {
          consumerBytes += CONSUMER_BYTES + name.length();
          return new Consumer();
        });
  }
}
