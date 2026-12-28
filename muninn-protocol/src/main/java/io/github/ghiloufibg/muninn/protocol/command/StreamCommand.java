package io.github.ghiloufibg.muninn.protocol.command;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.core.StreamId;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;

public sealed interface StreamCommand extends Command {

  /** Missing parts are chosen when the command runs. A sequence never comes without millis. */
  record RequestedId(OptionalLong millis, OptionalLong sequence) {}

  /**
   * Which entries to remove.
   *
   * @param limit how many to remove at most, where zero means any number
   */
  record Trimming(
      Optional<StreamId> minId, long maxLength, boolean approximate, OptionalLong limit) {}

  record Add(
      Bytes key,
      RequestedId id,
      List<Bytes> fields,
      boolean onlyIfPresent,
      Optional<Trimming> trimming)
      implements StreamCommand, GrowsMemory {}

  record Length(Bytes key) implements StreamCommand {}

  record Range(Bytes key, StreamId from, StreamId to, boolean reversed, OptionalLong count)
      implements StreamCommand {}

  record Delete(Bytes key, List<StreamId> ids) implements StreamCommand, ChangesData {}

  record Trim(Bytes key, Trimming trimming) implements StreamCommand, ChangesData {}

  record SetLastId(
      Bytes key, StreamId id, OptionalLong entriesAdded, Optional<StreamId> maxDeletedId)
      implements StreamCommand, ChangesData {}

  /**
   * Where to read from. An empty position means only what is new.
   *
   * @param startsWithLast whether to return the last entry if there is one
   */
  record Source(Bytes key, Optional<StreamId> after, boolean startsWithLast) {}

  /**
   * How long to wait if there is nothing to read.
   *
   * @param timeout empty to wait forever
   */
  record Waiting(Optional<Duration> timeout) {}

  /** Reading commands, which wait only if asked to. */
  sealed interface Reading extends StreamCommand, MayBlock permits Read, ReadGroup {

    List<Source> sources();

    Optional<Waiting> waiting();

    @Override
    default List<Bytes> keys() {
      return sources().stream().map(Source::key).toList();
    }

    @Override
    default Optional<Duration> timeout() {
      return waiting().flatMap(Waiting::timeout);
    }

    @Override
    default boolean waits() {
      return waiting().isPresent();
    }
  }

  record Read(List<Source> sources, OptionalLong count, Optional<Waiting> waiting)
      implements Reading {}

  record ReadGroup(
      Bytes group,
      Bytes consumer,
      List<Source> sources,
      OptionalLong count,
      Optional<Waiting> waiting,
      boolean withoutAcknowledgement)
      implements Reading, ChangesData {}

  record Acknowledge(Bytes key, Bytes group, List<StreamId> ids)
      implements StreamCommand, ChangesData {}

  record PendingSummary(Bytes key, Bytes group) implements StreamCommand {}

  record PendingDetails(
      Bytes key,
      Bytes group,
      long minIdleMillis,
      StreamId from,
      StreamId to,
      long count,
      Optional<Bytes> consumer)
      implements StreamCommand {}

  /**
   * Hands pending entries over to a consumer.
   *
   * @param idleMillis how long ago the delivery shall appear to have been, unless a time is given
   */
  record Claim(
      Bytes key,
      Bytes group,
      Bytes consumer,
      long minIdleMillis,
      List<StreamId> ids,
      OptionalLong idleMillis,
      OptionalLong deliveredAt,
      OptionalLong deliveries,
      boolean force,
      boolean onlyIds,
      Optional<StreamId> lastDelivered)
      implements StreamCommand, ChangesData {}

  record ClaimAutomatically(
      Bytes key,
      Bytes group,
      Bytes consumer,
      long minIdleMillis,
      StreamId start,
      long count,
      boolean onlyIds)
      implements StreamCommand, ChangesData {}

  /** An empty position means the end of the stream. */
  record CreateGroup(
      Bytes key,
      Bytes group,
      Optional<StreamId> position,
      boolean createStream,
      OptionalLong entriesRead)
      implements StreamCommand, GrowsMemory {}

  record MoveGroup(Bytes key, Bytes group, Optional<StreamId> position, OptionalLong entriesRead)
      implements StreamCommand, ChangesData {}

  record RemoveGroup(Bytes key, Bytes group) implements StreamCommand, ChangesData {}

  record CreateConsumer(Bytes key, Bytes group, Bytes consumer)
      implements StreamCommand, GrowsMemory {}

  record RemoveConsumer(Bytes key, Bytes group, Bytes consumer)
      implements StreamCommand, ChangesData {}

  record DescribeStream(Bytes key) implements StreamCommand {}

  /** Includes the groups and their consumers, each with up to that many of its entries. */
  record DescribeStreamFully(Bytes key, int count) implements StreamCommand {}

  record DescribeGroups(Bytes key) implements StreamCommand {}

  record DescribeConsumers(Bytes key, Bytes group) implements StreamCommand {}

  /** A delivery to restore. */
  record Delivery(StreamId id, long deliveredAt, long deliveries) {}

  /**
   * Written to logs and replicas in place of commands whose effect depends on the time.
   *
   * @param entriesRead negative if unknown
   * @param lastActive negative if never
   */
  record RestoreGroup(
      Bytes key,
      Bytes group,
      StreamId lastDelivered,
      long entriesRead,
      Bytes consumer,
      long lastSeen,
      long lastActive,
      List<Delivery> deliveries)
      implements StreamCommand, ChangesData {}
}
