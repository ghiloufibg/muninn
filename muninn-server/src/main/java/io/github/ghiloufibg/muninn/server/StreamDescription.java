package io.github.ghiloufibg.muninn.server;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.core.StreamId;
import io.github.ghiloufibg.muninn.core.exception.MuninnCommandException;
import io.github.ghiloufibg.muninn.protocol.Resp;
import io.github.ghiloufibg.muninn.protocol.command.StreamCommand;
import io.github.ghiloufibg.muninn.store.Db;
import io.github.ghiloufibg.muninn.store.RStream;
import io.github.ghiloufibg.muninn.store.StreamGroup;
import java.util.ArrayList;
import java.util.List;

/** Everything about one stream, for the FULL form of XINFO STREAM. */
final class StreamDescription {

  private StreamDescription() {}

  static Resp of(final Db db, final StreamCommand.DescribeStreamFully command) {
    final RStream stream =
        StreamCommands.find(db, command.key())
            .orElseThrow(() -> new MuninnCommandException("no such key"));
    final List<Resp> groups = new ArrayList<>();
    stream
        .groups()
        .forEach((name, group) -> groups.add(describe(stream, name, group, command.count())));
    final List<Resp> fields = StreamCommands.describeContents(stream);
    fields.add(Resp.bulk("entries"));
    fields.add(
        new Resp.ArrayReply(
            stream.range(StreamId.MIN, StreamId.MAX, command.count(), false).stream()
                .map(StreamCommands::entryReply)
                .toList()));
    fields.add(Resp.bulk("groups"));
    fields.add(new Resp.ArrayReply(groups));
    return new Resp.MapReply(fields);
  }

  private static Resp describe(
      final RStream stream, final Bytes name, final StreamGroup group, final int count) {
    final List<Resp> pending =
        group.pending().entrySet().stream()
            .limit(count)
            .map(
                entry ->
                    Resp.array(
                        Resp.bulk(entry.getKey().toString()),
                        Resp.bulk(entry.getValue().consumer()),
                        Resp.integer(entry.getValue().deliveredAt()),
                        Resp.integer(entry.getValue().deliveries())))
            .toList();
    final List<Resp> consumers = new ArrayList<>();
    group.consumers().forEach(consumer -> consumers.add(describe(group, consumer, count)));
    return new Resp.MapReply(
        List.of(
            Resp.bulk("name"),
            Resp.bulk(name),
            Resp.bulk("last-delivered-id"),
            Resp.bulk(group.lastDelivered().toString()),
            Resp.bulk("entries-read"),
            StreamGroupCommands.integerOrNull(group.entriesRead()),
            Resp.bulk("lag"),
            StreamGroupCommands.integerOrNull(stream.lag(group)),
            Resp.bulk("pel-count"),
            Resp.integer(group.pending().size()),
            Resp.bulk("pending"),
            new Resp.ArrayReply(pending),
            Resp.bulk("consumers"),
            new Resp.ArrayReply(consumers)));
  }

  private static Resp describe(final StreamGroup group, final Bytes consumer, final int count) {
    final List<Resp> pending =
        group.pendingOf(consumer).stream()
            .limit(count)
            .map(
                id -> {
                  final StreamGroup.Pending delivery = group.pending().get(id);
                  return Resp.array(
                      Resp.bulk(id.toString()),
                      Resp.integer(delivery.deliveredAt()),
                      Resp.integer(delivery.deliveries()));
                })
            .toList();
    return new Resp.MapReply(
        List.of(
            Resp.bulk("name"),
            Resp.bulk(consumer),
            Resp.bulk("seen-time"),
            Resp.integer(group.lastSeen(consumer)),
            Resp.bulk("active-time"),
            Resp.integer(group.lastActive(consumer)),
            Resp.bulk("pel-count"),
            Resp.integer(group.pendingOf(consumer).size()),
            Resp.bulk("pending"),
            new Resp.ArrayReply(pending)));
  }
}
