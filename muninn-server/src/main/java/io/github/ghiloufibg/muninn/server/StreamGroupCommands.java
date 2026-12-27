package io.github.ghiloufibg.muninn.server;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.core.StreamId;
import io.github.ghiloufibg.muninn.core.exception.MuninnCommandException;
import io.github.ghiloufibg.muninn.protocol.Resp;
import io.github.ghiloufibg.muninn.protocol.command.StreamCommand;
import io.github.ghiloufibg.muninn.protocol.command.StreamCommand.Delivery;
import io.github.ghiloufibg.muninn.protocol.command.StreamCommand.Source;
import io.github.ghiloufibg.muninn.store.Db;
import io.github.ghiloufibg.muninn.store.RStream;
import io.github.ghiloufibg.muninn.store.StreamEntry;
import io.github.ghiloufibg.muninn.store.StreamGroup;
import io.github.ghiloufibg.muninn.store.StreamGroup.Pending;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * Commands on the consumer groups of streams. Deliveries depend on the time, so logs and replicas
 * get their outcome instead.
 */
final class StreamGroupCommands {

  private static final int CLAIM_ATTEMPTS_PER_RESULT = 10;

  /** A group along with the stream it belongs to. */
  private record Located(Bytes key, RStream stream, Bytes name, StreamGroup group) {}

  private final InstantSource clock;
  private final Propagation propagation;

  StreamGroupCommands(final InstantSource clock, final Propagation propagation) {
    this.clock = clock;
    this.propagation = propagation;
  }

  Resp execute(final Db db, final StreamCommand command) {
    return switch (command) {
      case StreamCommand.ReadGroup read -> read(db, read);
      case StreamCommand.Acknowledge acknowledge -> acknowledge(db, acknowledge);
      case StreamCommand.PendingSummary summary -> summarize(db, summary);
      case StreamCommand.PendingDetails details -> listPending(db, details);
      case StreamCommand.Claim claim -> claim(db, claim);
      case StreamCommand.ClaimAutomatically claim -> claimAutomatically(db, claim);
      case StreamCommand.CreateGroup create -> createGroup(db, create);
      case StreamCommand.MoveGroup move -> {
        final Located target = locateForChange(db, move.key(), move.group());
        target.group().moveTo(move.position().orElse(target.stream().lastId()), move.entriesRead());
        db.put(move.key(), target.stream());
        yield Resp.OK;
      }
      case StreamCommand.RemoveGroup remove -> {
        final RStream stream = requireStream(db, remove.key());
        final boolean removed = stream.removeGroup(remove.group());
        if (removed) {
          db.put(remove.key(), stream);
        }
        yield Resp.integer(removed);
      }
      case StreamCommand.CreateConsumer create -> {
        final Located target = locateForChange(db, create.key(), create.group());
        final boolean isNew =
            !target.group().hasConsumer(create.consumer())
                && target.group().see(create.consumer(), clock.millis());
        if (isNew) {
          db.put(create.key(), target.stream());
        }
        yield Resp.integer(isNew);
      }
      case StreamCommand.RemoveConsumer remove -> {
        final Located target = locateForChange(db, remove.key(), remove.group());
        if (!target.group().hasConsumer(remove.consumer())) {
          yield Resp.integer(0);
        }
        final int forgotten = target.group().removeConsumer(remove.consumer());
        db.put(remove.key(), target.stream());
        yield Resp.integer(forgotten);
      }
      case StreamCommand.DescribeGroups describe -> describeGroups(db, describe);
      case StreamCommand.DescribeConsumers describe -> describeConsumers(db, describe);
      case StreamCommand.RestoreGroup restore -> restore(db, restore);
      default -> throw new IllegalArgumentException("not a command on groups");
    };
  }

  private Resp read(final Db db, final StreamCommand.ReadGroup command) {
    // Every group is looked up first, so that a missing one fails before anything is delivered.
    final List<Located> targets = new ArrayList<>();
    for (final Source source : command.sources()) {
      targets.add(
          locate(db, source.key(), command.group())
              .orElseThrow(
                  () ->
                      noGroup(source.key(), command.group(), " in XREADGROUP with GROUP option")));
    }
    final List<Resp> found = new ArrayList<>();
    for (int i = 0; i < targets.size(); i++) {
      final Located target = targets.get(i);
      final Optional<StreamId> after = command.sources().get(i).after();
      final Optional<List<Resp>> entries =
          after.isPresent()
              ? Optional.of(readAgain(db, target, command, after.get()))
              : readNew(db, target, command);
      if (entries.isPresent()) {
        found.add(Resp.bulk(target.key()));
        found.add(new Resp.ArrayReply(entries.get()));
      }
    }
    return found.isEmpty() ? Resp.NullReply.ARRAY : new Resp.KeyedReply(found);
  }

  private Optional<List<Resp>> readNew(
      final Db db, final Located target, final StreamCommand.ReadGroup command) {
    final StreamGroup group = target.group();
    final List<StreamEntry> entries =
        StreamCommands.entriesAfter(target.stream(), group.lastDelivered(), command.count());
    final long now = clock.millis();
    refresh(group, command.consumer(), now);
    if (entries.isEmpty()) {
      return Optional.empty();
    }
    group.see(command.consumer(), now);
    final List<Delivery> deliveries = new ArrayList<>();
    for (final StreamEntry entry : entries) {
      group.moveTo(entry.id(), countRead(target.stream(), group, entry.id()));
      if (!command.withoutAcknowledgement()) {
        group.assign(entry.id(), new Pending(command.consumer(), now, 1));
        deliveries.add(new Delivery(entry.id(), now, 1));
      }
    }
    save(db, target, command.consumer(), deliveries);
    return Optional.of(entries.stream().map(StreamCommands::entryReply).toList());
  }

  /** Repeats what this consumer has received but not acknowledged. */
  private List<Resp> readAgain(
      final Db db,
      final Located target,
      final StreamCommand.ReadGroup command,
      final StreamId after) {
    final StreamGroup group = target.group();
    final long now = clock.millis();
    final RStream.Lookup lookup = target.stream().lookup();
    final boolean isNew = group.see(command.consumer(), now);
    final List<StreamId> ids =
        group.pendingOf(command.consumer()).tailSet(after, false).stream()
            .limit(command.count().orElse(Long.MAX_VALUE))
            .toList();
    final List<Resp> replies = new ArrayList<>();
    final List<Delivery> deliveries = new ArrayList<>();
    for (final StreamId id : ids) {
      final Optional<StreamEntry> entry = lookup.find(id);
      if (entry.isEmpty()) {
        replies.add(Resp.array(Resp.bulk(id.toString()), Resp.NullReply.ARRAY));
        continue;
      }
      final long count = group.pending().get(id).deliveries() + 1;
      group.assign(id, new Pending(command.consumer(), now, count));
      deliveries.add(new Delivery(id, now, count));
      replies.add(StreamCommands.entryReply(entry.get()));
    }
    if (isNew || !deliveries.isEmpty()) {
      save(db, target, command.consumer(), deliveries);
    }
    return replies;
  }

  private static OptionalLong countRead(
      final RStream stream, final StreamGroup group, final StreamId id) {
    return group.entriesRead().isPresent() && !stream.hasGapsFrom(id)
        ? OptionalLong.of(group.entriesRead().getAsLong() + 1)
        : stream.countAddedUpTo(id);
  }

  private static Resp acknowledge(final Db db, final StreamCommand.Acknowledge command) {
    final Optional<Located> target = locate(db, command.key(), command.group());
    if (target.isEmpty()) {
      return Resp.integer(0);
    }
    final long acknowledged =
        command.ids().stream().filter(target.get().group()::acknowledge).count();
    if (acknowledged > 0) {
      db.put(command.key(), target.get().stream());
    }
    return Resp.integer(acknowledged);
  }

  private static Resp summarize(final Db db, final StreamCommand.PendingSummary command) {
    final StreamGroup group = require(db, command.key(), command.group()).group();
    final NavigableMap<StreamId, Pending> pending = group.pending();
    if (pending.isEmpty()) {
      return Resp.array(
          Resp.integer(0), Resp.NullReply.BULK, Resp.NullReply.BULK, Resp.NullReply.ARRAY);
    }
    final List<Resp> consumers = new ArrayList<>();
    for (final Bytes consumer : group.consumers()) {
      final int count = group.pendingOf(consumer).size();
      if (count > 0) {
        consumers.add(Resp.array(Resp.bulk(consumer), Resp.bulk(Integer.toString(count))));
      }
    }
    return Resp.array(
        Resp.integer(pending.size()),
        Resp.bulk(pending.firstKey().toString()),
        Resp.bulk(pending.lastKey().toString()),
        new Resp.ArrayReply(consumers));
  }

  private Resp listPending(final Db db, final StreamCommand.PendingDetails command) {
    final StreamGroup group = require(db, command.key(), command.group()).group();
    final List<Resp> replies = new ArrayList<>();
    if (command.from().compareTo(command.to()) > 0) {
      return new Resp.ArrayReply(replies);
    }
    final long now = clock.millis();
    for (final Map.Entry<StreamId, Pending> entry :
        group.pending().subMap(command.from(), true, command.to(), true).entrySet()) {
      if (replies.size() >= command.count()) {
        break;
      }
      final Pending pending = entry.getValue();
      final long idle = Math.max(0, now - pending.deliveredAt());
      if (idle >= command.minIdleMillis()
          && command.consumer().map(pending.consumer()::equals).orElse(true)) {
        replies.add(
            Resp.array(
                Resp.bulk(entry.getKey().toString()),
                Resp.bulk(pending.consumer()),
                Resp.integer(idle),
                Resp.integer(pending.deliveries())));
      }
    }
    return new Resp.ArrayReply(replies);
  }

  private Resp claim(final Db db, final StreamCommand.Claim command) {
    final Located target = require(db, command.key(), command.group());
    final StreamGroup group = target.group();
    final long now = clock.millis();
    final RStream.Lookup lookup = target.stream().lookup();
    refresh(group, command.consumer(), now);
    final boolean advances =
        command.lastDelivered().filter(id -> id.compareTo(group.lastDelivered()) > 0).isPresent();
    if (advances) {
      group.moveTo(command.lastDelivered().get(), group.entriesRead());
    }
    final long requestedTime = command.deliveredAt().orElse(now - command.idleMillis().orElse(0));
    final long deliveredAt = requestedTime < 0 || requestedTime > now ? now : requestedTime;
    final List<Resp> replies = new ArrayList<>();
    final List<StreamId> deleted = new ArrayList<>();
    final List<Delivery> deliveries = new ArrayList<>();
    for (final StreamId id : command.ids()) {
      final Optional<Pending> pending = Optional.ofNullable(group.pending().get(id));
      final Optional<StreamEntry> entry = lookup.find(id);
      if (entry.isEmpty()) {
        if (group.acknowledge(id)) {
          deleted.add(id);
        }
        continue;
      }
      if (pending.isEmpty() && !command.force()
          || pending
              .filter(held -> now - held.deliveredAt() < command.minIdleMillis())
              .isPresent()) {
        continue;
      }
      final long before = pending.map(Pending::deliveries).orElse(1L);
      final long count = command.deliveries().orElse(command.onlyIds() ? before : before + 1);
      group.see(command.consumer(), now);
      group.assign(id, new Pending(command.consumer(), deliveredAt, count));
      deliveries.add(new Delivery(id, deliveredAt, count));
      replies.add(claimReply(entry.get(), command.onlyIds()));
    }
    if (advances) {
      db.put(command.key(), target.stream());
      propagation.add(
          "XGROUP",
          Bytes.of("SETID"),
          command.key(),
          command.group(),
          Bytes.of(group.lastDelivered().toString()),
          Bytes.of("ENTRIESREAD"),
          Bytes.of(group.entriesRead().orElse(-1)));
    }
    saveDeleted(db, target, deleted);
    if (!deliveries.isEmpty()) {
      save(db, target, command.consumer(), deliveries);
    }
    return new Resp.ArrayReply(replies);
  }

  private Resp claimAutomatically(final Db db, final StreamCommand.ClaimAutomatically command) {
    final Located target = require(db, command.key(), command.group());
    final StreamGroup group = target.group();
    final long now = clock.millis();
    final RStream.Lookup lookup = target.stream().lookup();
    refresh(group, command.consumer(), now);
    final List<Resp> claimed = new ArrayList<>();
    final List<StreamId> deleted = new ArrayList<>();
    final List<Delivery> deliveries = new ArrayList<>();
    long attempts = command.count() * CLAIM_ATTEMPTS_PER_RESULT;
    StreamId next = StreamId.MIN;
    // Looked up one by one, as claiming changes what is pending.
    Map.Entry<StreamId, Pending> candidate = group.pending().ceilingEntry(command.start());
    while (candidate != null) {
      final StreamId id = candidate.getKey();
      if (attempts-- == 0 || claimed.size() + deleted.size() == command.count()) {
        next = id;
        break;
      }
      final Pending pending = candidate.getValue();
      final Optional<StreamEntry> entry = lookup.find(id);
      if (entry.isEmpty()) {
        group.acknowledge(id);
        deleted.add(id);
      } else if (now - pending.deliveredAt() >= command.minIdleMillis()) {
        final long count = pending.deliveries() + (command.onlyIds() ? 0 : 1);
        group.see(command.consumer(), now);
        group.assign(id, new Pending(command.consumer(), now, count));
        deliveries.add(new Delivery(id, now, count));
        claimed.add(claimReply(entry.get(), command.onlyIds()));
      }
      candidate = group.pending().higherEntry(id);
    }
    saveDeleted(db, target, deleted);
    if (!deliveries.isEmpty()) {
      save(db, target, command.consumer(), deliveries);
    }
    return Resp.array(
        Resp.bulk(next.toString()), new Resp.ArrayReply(claimed), Resp.bulkArray(texts(deleted)));
  }

  private static Resp claimReply(final StreamEntry entry, final boolean onlyId) {
    return onlyId ? Resp.bulk(entry.id().toString()) : StreamCommands.entryReply(entry);
  }

  private static Resp createGroup(final Db db, final StreamCommand.CreateGroup command) {
    final Optional<RStream> existing = StreamCommands.find(db, command.key());
    final RStream stream =
        command.createStream()
            ? existing.orElseGet(RStream::new)
            : requireStream(db, command.key());
    final StreamGroup group =
        new StreamGroup(command.position().orElse(stream.lastId()), command.entriesRead());
    if (!stream.addGroup(command.group(), group)) {
      throw new MuninnCommandException("BUSYGROUP", "Consumer Group name already exists");
    }
    db.put(command.key(), stream);
    return Resp.OK;
  }

  private static Resp describeGroups(final Db db, final StreamCommand.DescribeGroups command) {
    final RStream stream =
        StreamCommands.find(db, command.key())
            .orElseThrow(() -> new MuninnCommandException("no such key"));
    final List<Resp> replies = new ArrayList<>();
    stream
        .groups()
        .forEach(
            (name, group) ->
                replies.add(
                    new Resp.MapReply(
                        List.of(
                            Resp.bulk("name"),
                            Resp.bulk(name),
                            Resp.bulk("consumers"),
                            Resp.integer(group.consumerCount()),
                            Resp.bulk("pending"),
                            Resp.integer(group.pending().size()),
                            Resp.bulk("last-delivered-id"),
                            Resp.bulk(group.lastDelivered().toString()),
                            Resp.bulk("entries-read"),
                            integerOrNull(group.entriesRead()),
                            Resp.bulk("lag"),
                            integerOrNull(lag(stream, group))))));
    return new Resp.ArrayReply(replies);
  }

  /** How many entries still wait to be delivered, if that can be told. */
  private static OptionalLong lag(final RStream stream, final StreamGroup group) {
    if (stream.entriesAdded() == 0) {
      return OptionalLong.of(0);
    }
    final OptionalLong read =
        group.entriesRead().isPresent() && !stream.hasGapsFrom(group.lastDelivered())
            ? group.entriesRead()
            : stream.countAddedUpTo(group.lastDelivered());
    return read.isPresent()
        ? OptionalLong.of(stream.entriesAdded() - read.getAsLong())
        : OptionalLong.empty();
  }

  private static Resp integerOrNull(final OptionalLong value) {
    return value.isPresent() ? Resp.integer(value.getAsLong()) : Resp.NullReply.BULK;
  }

  private Resp describeConsumers(final Db db, final StreamCommand.DescribeConsumers command) {
    if (StreamCommands.find(db, command.key()).isEmpty()) {
      throw new MuninnCommandException("no such key");
    }
    final StreamGroup group = locateForChange(db, command.key(), command.group()).group();
    final List<Resp> replies = new ArrayList<>();
    for (final Bytes consumer : group.consumers()) {
      replies.add(
          new Resp.MapReply(
              List.of(
                  Resp.bulk("name"),
                  Resp.bulk(consumer),
                  Resp.bulk("pending"),
                  Resp.integer(group.pendingOf(consumer).size()),
                  Resp.bulk("idle"),
                  Resp.integer(Math.max(0, clock.millis() - group.lastSeen(consumer))))));
    }
    return new Resp.ArrayReply(replies);
  }

  private static Resp restore(final Db db, final StreamCommand.RestoreGroup command) {
    final Located target = require(db, command.key(), command.group());
    final StreamGroup group = target.group();
    group.moveTo(
        command.lastDelivered(),
        command.entriesRead() < 0 ? OptionalLong.empty() : OptionalLong.of(command.entriesRead()));
    group.see(command.consumer(), command.lastSeen());
    for (final Delivery delivery : command.deliveries()) {
      group.assign(
          delivery.id(),
          new Pending(command.consumer(), delivery.deliveredAt(), delivery.deliveries()));
    }
    db.put(command.key(), target.stream());
    return Resp.OK;
  }

  /** Entries that are gone from the stream cannot be claimed, and stop being pending. */
  private void saveDeleted(final Db db, final Located target, final List<StreamId> deleted) {
    if (!deleted.isEmpty()) {
      db.put(target.key(), target.stream());
      final List<Bytes> arguments = new ArrayList<>(List.of(target.key(), target.name()));
      arguments.addAll(texts(deleted));
      propagation.add("XACK", arguments.toArray(Bytes[]::new));
    }
  }

  private static List<Bytes> texts(final List<StreamId> ids) {
    return ids.stream().map(id -> Bytes.of(id.toString())).toList();
  }

  /** Notes that a consumer is active, even if there was nothing for it. */
  private static void refresh(final StreamGroup group, final Bytes consumer, final long now) {
    if (group.hasConsumer(consumer)) {
      group.see(consumer, now);
    }
  }

  private void save(
      final Db db, final Located target, final Bytes consumer, final List<Delivery> deliveries) {
    final StreamGroup group = target.group();
    final long now = clock.millis();
    group.see(consumer, now);
    db.put(target.key(), target.stream());
    final List<Bytes> outcome =
        new ArrayList<>(
            List.of(
                target.key(),
                target.name(),
                Bytes.of(group.lastDelivered().toString()),
                Bytes.of(group.entriesRead().orElse(-1)),
                consumer,
                Bytes.of(now)));
    for (final Delivery delivery : deliveries) {
      outcome.add(Bytes.of(delivery.id().toString()));
      outcome.add(Bytes.of(delivery.deliveredAt()));
      outcome.add(Bytes.of(delivery.deliveries()));
    }
    propagation.add("XGROUPSTATE", outcome.toArray(Bytes[]::new));
  }

  private static Optional<Located> locate(final Db db, final Bytes key, final Bytes group) {
    return StreamCommands.find(db, key)
        .flatMap(
            stream -> stream.group(group).map(found -> new Located(key, stream, group, found)));
  }

  private static Located require(final Db db, final Bytes key, final Bytes group) {
    return locate(db, key, group).orElseThrow(() -> noGroup(key, group, ""));
  }

  private static Located locateForChange(final Db db, final Bytes key, final Bytes group) {
    final RStream stream = requireStream(db, key);
    return stream
        .group(group)
        .map(found -> new Located(key, stream, group, found))
        .orElseThrow(
            () ->
                new MuninnCommandException(
                    "NOGROUP",
                    "No such consumer group '" + group + "' for key name '" + key + "'"));
  }

  private static RStream requireStream(final Db db, final Bytes key) {
    return StreamCommands.find(db, key)
        .orElseThrow(
            () ->
                new MuninnCommandException(
                    "The XGROUP subcommand requires the key to exist. Note that for CREATE you may"
                        + " want to use the MKSTREAM option to create an empty stream"
                        + " automatically."));
  }

  private static MuninnCommandException noGroup(
      final Bytes key, final Bytes group, final String context) {
    return new MuninnCommandException(
        "NOGROUP", "No such key '" + key + "' or consumer group '" + group + "'" + context);
  }
}
