package io.github.ghiloufibg.muninn.server;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.ghiloufibg.muninn.protocol.command.ReplicationCommand.Address;
import io.github.ghiloufibg.muninn.protocol.command.ReplicationCommand.DataPosition;
import java.time.Duration;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.PriorityQueue;
import java.util.Random;
import java.util.stream.IntStream;

/**
 * A group of members in one thread, with simulated time, delays, losses, crashes and pauses. It
 * checks after every step that at most one member accepts writes and that each term has at most one
 * primary. Data confirmed by a majority must survive unless members restart, which forget how
 * recent their data is.
 */
final class ElectionSimulation {

  static final long TIMEOUT_MILLIS = 1_000;

  private static final long STEP_MILLIS = 10;

  private record Event(long at, long order, Runnable action) {}

  private final class Member implements Election.Host {
    private final int index;
    private Election election;
    private Election.Ballot stored = new Election.Ballot(0, Optional.empty());
    private DataPosition position = new DataPosition(0, DataPosition.EMPTY, false);
    private boolean alive = true;
    private long pausedUntil;

    private Member(final int index) {
      this.index = index;
    }

    private void start() {
      election =
          new Election(
              address(index),
              IntStream.range(0, members.length)
                  .filter(other -> other != index)
                  .mapToObj(ElectionSimulation::address)
                  .toList(),
              Duration.ofMillis(TIMEOUT_MILLIS),
              random,
              this,
              stored,
              nanos());
    }

    private boolean isRunning() {
      return alive && now >= pausedUntil;
    }

    @Override
    public DataPosition position() {
      return position;
    }

    @Override
    public void save(final Election.Ballot ballot) {
      assertThat(ballot.term()).isGreaterThanOrEqualTo(stored.term());
      stored = ballot;
    }

    @Override
    public void send(final Address target, final Election.Message message) {
      final Member receiver = members[target.port() - 1];
      final DataPosition attached = position;
      final Election sender = election;
      deliver(
          this,
          receiver,
          () -> {
            final Election.Answer answer =
                receiver.election.receive(
                    address(index), message.kind(), message.term(), attached, nanos());
            deliver(
                receiver,
                this,
                () -> {
                  if (election == sender) {
                    election.answered(target, message, answer, nanos());
                  }
                });
          });
    }

    @Override
    public void lead(final long term) {
      assertThat(primaries.put(term, index)).as("primary of term %d", term).isNull();
      startingPoints.put(term, position);
      position = new DataPosition(term, 0, true);
    }

    @Override
    public void stepDown() {
      // The position stays, as it still describes the data.
    }

    @Override
    public void follow(final Address leader) {
      // Copying is part of each step.
    }
  }

  private final Random random;
  private final Member[] members;
  private final boolean[][] cut;
  private final Map<Long, Integer> primaries = new HashMap<>();
  private final Map<Long, DataPosition> startingPoints = new HashMap<>();
  private final PriorityQueue<Event> events =
      new PriorityQueue<>(Comparator.comparingLong(Event::at).thenComparingLong(Event::order));
  private DataPosition confirmed = new DataPosition(0, DataPosition.EMPTY, false);
  private boolean restarted;
  private boolean idle;
  private long now;
  private long order;

  ElectionSimulation(final int size, final long seed) {
    random = new Random(seed);
    cut = new boolean[size][size];
    members = new Member[size];
    for (int i = 0; i < size; i++) {
      members[i] = new Member(i);
    }
    List.of(members).forEach(Member::start);
  }

  void run(final long millis) {
    final long end = now + millis;
    while (now < end) {
      now += STEP_MILLIS;
      while (!events.isEmpty() && events.peek().at() <= now) {
        events.remove().action().run();
        check();
      }
      for (final Member member : members) {
        if (member.isRunning()) {
          member.election.tick(nanos());
          check();
        }
      }
      writeAndCopy();
    }
  }

  void runWithRandomFailures(final long millis) {
    final long end = now + millis;
    // Half of the runs have no restarts, so that they can check that confirmed data survives.
    final boolean mayRestart = random.nextBoolean();
    while (now < end) {
      // Without writes, a member that was cut off is as up to date as the others.
      idle = random.nextBoolean();
      final int victim = random.nextInt(members.length);
      switch (random.nextInt(mayRestart ? 7 : 5)) {
        case 0 -> isolate(victim);
        case 1 -> cut[victim][random.nextInt(members.length)] = true;
        case 2 -> members[victim].pausedUntil = now + random.nextLong(4 * TIMEOUT_MILLIS);
        case 5 -> crash(victim);
        case 6 -> List.of(members).forEach(member -> restart(member.index));
        default -> reconnectAll();
      }
      run(random.nextLong(3 * TIMEOUT_MILLIS) + STEP_MILLIS);
    }
  }

  void healAll() {
    idle = false;
    reconnectAll();
    for (final Member member : members) {
      member.pausedUntil = 0;
      restart(member.index);
    }
  }

  void giveData(final int member) {
    members[member].position = new DataPosition(0, DataPosition.UNKNOWN, false);
  }

  void crash(final int member) {
    members[member].alive = false;
  }

  void restart(final int index) {
    final Member member = members[index];
    if (!member.alive) {
      restarted = true;
      member.alive = true;
      final DataPosition before = member.position;
      member.position =
          new DataPosition(
              before.term(),
              before.hasData() ? DataPosition.UNKNOWN : DataPosition.EMPTY,
              before.fromPrimary());
      member.start();
    }
  }

  void isolate(final int member) {
    for (int other = 0; other < members.length; other++) {
      cut[member][other] = true;
      cut[other][member] = true;
    }
  }

  void disconnect(final int one, final int other) {
    cut[one][other] = true;
    cut[other][one] = true;
  }

  void stopWriting() {
    idle = true;
  }

  void reconnectAll() {
    for (final boolean[] row : cut) {
      Arrays.fill(row, false);
    }
  }

  long term(final int member) {
    return members[member].election.term();
  }

  OptionalInt writablePrimary() {
    return List.of(members).stream()
        .filter(Member::isRunning)
        .filter(member -> member.election.mayWrite(nanos()))
        .mapToInt(member -> member.index)
        .findFirst();
  }

  private void check() {
    // Paused members count as well, since they carry on where they stopped.
    assertThat(
            List.of(members).stream()
                .filter(member -> member.alive && member.election.mayWrite(nanos()))
                .count())
        .isLessThanOrEqualTo(1);
  }

  private void writeAndCopy() {
    final OptionalInt writable = writablePrimary();
    if (writable.isPresent() && !idle) {
      final Member primary = members[writable.getAsInt()];
      primary.position =
          new DataPosition(primary.position.term(), primary.position.offset() + 1, true);
    }
    for (final Member member : members) {
      final Optional<Address> leader = member.election.leader();
      if (!member.isRunning() || member.election.isLeading() || leader.isEmpty()) {
        continue;
      }
      final Member source = members[leader.get().port() - 1];
      if (source.isRunning() && source.election.isLeading() && isConnected(source, member)) {
        member.position = new DataPosition(source.position.term(), source.position.offset(), false);
      }
    }
    for (final Member member : members) {
      confirmIfHeldByMajority(member.position);
    }
  }

  /** A later term does not count, since its primary may have started without this data. */
  private void confirmIfHeldByMajority(final DataPosition position) {
    final long holders =
        List.of(members).stream()
            .map(Member::position)
            .filter(held -> held.term() == position.term() && held.offset() >= position.offset())
            .count();
    if (holders <= members.length / 2 || position.compareTo(confirmed) <= 0) {
      return;
    }
    // Winning late in an outdated term is harmless, as no majority confirms it any more.
    if (position.term() > confirmed.term() && !restarted) {
      assertThat(startingPoints.get(position.term())).isGreaterThanOrEqualTo(confirmed);
    }
    confirmed = new DataPosition(position.term(), position.offset(), false);
  }

  private boolean isConnected(final Member from, final Member to) {
    return !cut[from.index][to.index] && !cut[to.index][from.index];
  }

  private void deliver(final Member from, final Member to, final Runnable action) {
    final long arrival = now + random.nextLong(random.nextInt(20) == 0 ? 800 : 15);
    events.add(
        new Event(
            arrival,
            order++,
            () -> {
              if (cut[from.index][to.index] || !to.alive) {
                return;
              }
              if (to.isRunning()) {
                action.run();
              } else {
                events.add(new Event(to.pausedUntil, order++, action));
              }
            }));
  }

  private long nanos() {
    return Duration.ofMillis(now).toNanos();
  }

  private static Address address(final int index) {
    return new Address("member", index + 1);
  }
}
