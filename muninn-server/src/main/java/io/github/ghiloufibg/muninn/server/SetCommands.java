package io.github.ghiloufibg.muninn.server;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.protocol.Resp;
import io.github.ghiloufibg.muninn.protocol.command.ScanOptions;
import io.github.ghiloufibg.muninn.protocol.command.SetCommand;
import io.github.ghiloufibg.muninn.store.Db;
import io.github.ghiloufibg.muninn.store.EncodingLimits;
import io.github.ghiloufibg.muninn.store.Keyspace;
import io.github.ghiloufibg.muninn.store.RSet;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.random.RandomGenerator;
import java.util.stream.Stream;

final class SetCommands {

  private final EncodingLimits limits;
  private final RandomGenerator random;
  private final Propagation propagation;

  SetCommands(final Keyspace keyspace, final Propagation propagation) {
    this.propagation = propagation;
    this.limits = keyspace.encodingLimits();
    this.random = keyspace.random();
  }

  Resp execute(final Db db, final SetCommand command) {
    return switch (command) {
      case SetCommand.Scan scan -> scan(db, scan);
      case SetCommand.Add add -> add(db, add);
      case SetCommand.Remove remove -> remove(db, remove);
      case SetCommand.Members members -> setReply(members(db, members.key()));
      case SetCommand.IsMember isMember ->
          Resp.integer(
              find(db, isMember.key()).filter(set -> set.contains(isMember.member())).isPresent());
      case SetCommand.Cardinality cardinality ->
          Resp.integer(find(db, cardinality.key()).map(RSet::size).orElse(0));
      case SetCommand.Pop pop -> pop(db, pop);
      case SetCommand.RandomMember member -> randomMember(db, member);
      case SetCommand.Combine combine -> setReply(combine(db, combine));
      case SetCommand.CombineInto into -> {
        final RSet result = new RSet(limits);
        combine(db, into.source()).forEach(result::add);
        db.replace(into.destination(), result);
        yield Resp.integer(result.size());
      }
      case SetCommand.CountIntersection count -> {
        final int size =
            combine(db, new SetCommand.Combine(SetCommand.Operation.INTERSECTION, count.keys()))
                .size();
        yield Resp.integer(count.limit() == 0 ? size : Math.min(size, count.limit()));
      }
      case SetCommand.AreMembers are -> {
        final Optional<RSet> set = find(db, are.key());
        yield new Resp.ArrayReply(
            are.members().stream().map(member -> Resp.integer(contains(set, member))).toList());
      }
      case SetCommand.Move move -> move(db, move);
    };
  }

  private Resp add(final Db db, final SetCommand.Add command) {
    final RSet set = find(db, command.key()).orElseGet(() -> new RSet(limits));
    final long added = command.members().stream().filter(set::add).count();
    if (added > 0) {
      db.put(command.key(), set);
    }
    return Resp.integer(added);
  }

  private Resp move(final Db db, final SetCommand.Move command) {
    final Optional<RSet> source = find(db, command.source());
    if (source.isEmpty()) {
      return Resp.integer(0);
    }
    final RSet destination = find(db, command.destination()).orElseGet(() -> new RSet(limits));
    if (command.source().equals(command.destination())) {
      return Resp.integer(source.get().contains(command.member()));
    }
    if (!source.get().remove(command.member())) {
      return Resp.integer(0);
    }
    db.put(command.source(), source.get());
    if (destination.add(command.member())) {
      db.put(command.destination(), destination);
    }
    return Resp.integer(1);
  }

  private static Resp remove(final Db db, final SetCommand.Remove command) {
    final Optional<RSet> set = find(db, command.key());
    if (set.isEmpty()) {
      return Resp.integer(0);
    }
    final long removed = command.members().stream().filter(set.get()::remove).count();
    if (removed > 0) {
      db.put(command.key(), set.get());
    }
    return Resp.integer(removed);
  }

  private Resp pop(final Db db, final SetCommand.Pop command) {
    final Optional<RSet> existing = find(db, command.key());
    if (existing.isEmpty()) {
      return command.count().isPresent() ? setReply(List.of()) : Resp.NullReply.BULK;
    }
    final RSet set = existing.get();
    final int count = Math.min(command.count().orElse(1), set.size());
    final List<Bytes> popped = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      final Bytes member = set.random(random);
      set.remove(member);
      popped.add(member);
    }
    if (count > 0) {
      db.put(command.key(), set);
      propagation.replaceWith(
          "SREM", Stream.concat(Stream.of(command.key()), popped.stream()).toArray(Bytes[]::new));
    }
    return command.count().isPresent() ? setReply(popped) : Resp.bulk(popped.getFirst());
  }

  private Resp randomMember(final Db db, final SetCommand.RandomMember command) {
    final Optional<RSet> set = find(db, command.key());
    if (command.count().isEmpty()) {
      return Resp.bulk(set.map(existing -> existing.random(random)).orElse(null));
    }
    if (set.isEmpty()) {
      return Resp.array();
    }
    final int count = command.count().getAsInt();
    if (count < 0) {
      final List<Bytes> picks = new ArrayList<>();
      for (int i = 0; i < -count; i++) {
        picks.add(set.get().random(random));
      }
      return Resp.bulkArray(picks);
    }
    final List<Bytes> members = set.get().members();
    final int distinct = Math.min(count, members.size());
    for (int i = 0; i < distinct; i++) {
      Collections.swap(members, i, random.nextInt(i, members.size()));
    }
    return Resp.bulkArray(members.subList(0, distinct));
  }

  private static Set<Bytes> combine(final Db db, final SetCommand.Combine command) {
    // Every key is read first so that a wrong type fails whatever the other sets hold.
    final List<Optional<RSet>> sets = command.keys().stream().map(key -> find(db, key)).toList();
    final Set<Bytes> result = new LinkedHashSet<>();
    sets.getFirst().ifPresent(set -> set.forEach(result::add));
    for (final Optional<RSet> other : sets.subList(1, sets.size())) {
      switch (command.operation()) {
        case UNION -> other.ifPresent(set -> set.forEach(result::add));
        case INTERSECTION -> result.removeIf(member -> !contains(other, member));
        case DIFFERENCE -> result.removeIf(member -> contains(other, member));
      }
    }
    return result;
  }

  private static boolean contains(final Optional<RSet> set, final Bytes member) {
    return set.isPresent() && set.get().contains(member);
  }

  private static List<Bytes> members(final Db db, final Bytes key) {
    return find(db, key).map(RSet::members).orElse(List.of());
  }

  private static Resp setReply(final Collection<Bytes> members) {
    return new Resp.SetReply(members.stream().map(Resp::bulk).toList());
  }

  private static Optional<RSet> find(final Db db, final Bytes key) {
    return db.find(key, RSet.class);
  }

  private static Resp scan(final Db db, final SetCommand.Scan command) {
    final Optional<RSet> found = db.find(command.key(), RSet.class);
    if (found.isEmpty()) {
      return KeyCommands.scanReply(0, List.of());
    }
    final ScanOptions options = command.options();
    final List<Bytes> elements = new ArrayList<>();
    final long next =
        found
            .get()
            .scan(
                options.cursor(),
                options.count(),
                member -> {
                  if (options.matches(member)) {
                    elements.add(member);
                  }
                });
    return KeyCommands.scanReply(next, elements);
  }
}
