package io.github.ghiloufibg.muninn.server;

import io.github.ghiloufibg.muninn.protocol.command.ReplicationCommand.Address;
import io.github.ghiloufibg.muninn.protocol.command.ReplicationCommand.DataPosition;
import io.github.ghiloufibg.muninn.protocol.command.ReplicationCommand.MemberMessage.Kind;
import java.time.Duration;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.random.RandomGenerator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Decides which member of a fixed group is the primary, following Raft's leader election.
 *
 * <p>Two members never accept writes at the same time. A leader may write only while a majority has
 * confirmed it within the lease, and whoever confirmed it votes for nobody else until a longer time
 * has passed. Any two majorities share a member, so no rival can win before the lease has ended.
 */
final class Election {

  private static final Logger LOG = LoggerFactory.getLogger(Election.class);
  private static final int HEARTBEATS_PER_TIMEOUT = 5;
  // Leaves room for clocks that run at slightly different speeds.
  private static final double LEASE_SHARE = 0.8;
  private static final int ROUNDS_LEFT_TO_BETTER_CANDIDATES = 5;

  private enum Phase {
    FOLLOWING,
    /** Asking whether an election could be won, which disturbs nobody if it could not. */
    POLLING,
    VOTING,
    LEADING
  }

  /** Must survive a restart, or a member could vote twice in one term. */
  record Ballot(long term, Optional<Address> votedFor) {}

  record Message(Kind kind, long term, long sentAt) {}

  record Answer(long term, boolean granted, DataPosition position) {}

  interface Host {

    /** How recent this member's data is. */
    DataPosition position();

    /** Returns once the ballot is safely stored. */
    void save(Ballot ballot);

    /** May lose the message. */
    void send(Address member, Message message);

    void lead(long term);

    void stepDown();

    void follow(Address leader);
  }

  private final Address self;
  private final List<Address> others;
  private final long timeout;
  private final RandomGenerator random;
  private final Host host;
  private final Map<Address, Answer> answers = new HashMap<>();
  private final Map<Address, Long> confirmations = new HashMap<>();

  private Ballot ballot;
  private Phase phase = Phase.FOLLOWING;
  private Optional<Address> leader = Optional.empty();
  private long lastHeard;
  private long electionDue;
  private long pollEnds;
  private long nextHeartbeat;
  private long leaseEnds;
  private boolean leased;
  private int roundsOutranked;
  private boolean reportedConflict;

  Election(
      final Address self,
      final List<Address> others,
      final Duration timeout,
      final RandomGenerator random,
      final Host host,
      final Ballot ballot,
      final long now) {
    this.self = self;
    this.others = List.copyOf(others);
    this.timeout = timeout.toNanos();
    this.random = random;
    this.host = host;
    this.ballot = ballot;
    // A restarted member may have confirmed a leader just before, so it waits as if it had.
    heard(now);
  }

  long term() {
    return ballot.term();
  }

  Optional<Address> leader() {
    return leader;
  }

  boolean isLeading() {
    return phase == Phase.LEADING;
  }

  boolean mayWrite(final long now) {
    return phase == Phase.LEADING && leased && now - leaseEnds < 0;
  }

  void tick(final long now) {
    if (phase == Phase.LEADING) {
      if (now - nextHeartbeat >= 0) {
        sendHeartbeats(now);
      }
    } else if (phase == Phase.POLLING && now - pollEnds >= 0) {
      concludePoll(now);
    } else if (now - electionDue >= 0) {
      startPoll(now);
    }
  }

  /** Handles a message from another member and returns the answer to it. */
  Answer receive(
      final Address sender,
      final Kind kind,
      final long term,
      final DataPosition position,
      final long now) {
    final boolean granted =
        switch (kind) {
          case POLL -> term > term() && isFreeToVote(now) && isRecentEnough(position);
          case VOTE -> vote(sender, term, position, now);
          case HEARTBEAT -> confirm(sender, term, now);
        };
    return new Answer(term(), granted, host.position());
  }

  void answered(final Address member, final Message message, final Answer answer, final long now) {
    if (answer.term() > term()) {
      moveTo(answer.term());
      return;
    }
    switch (message.kind()) {
      case POLL -> {
        if (phase == Phase.POLLING && message.term() == term() + 1) {
          answers.put(member, answer);
          if (answers.size() == others.size()) {
            concludePoll(now);
          }
        }
      }
      case VOTE -> {
        if (phase == Phase.VOTING && message.term() == term()) {
          answers.put(member, answer);
          if (isMajority(countGranted())) {
            startLeading(now);
          }
        }
      }
      case HEARTBEAT -> {
        if (phase == Phase.LEADING && message.term() == term() && answer.granted()) {
          confirmations.merge(member, message.sentAt(), (a, b) -> a - b > 0 ? a : b);
          extendLease();
        }
      }
    }
  }

  private void startPoll(final long now) {
    phase = Phase.POLLING;
    leader = Optional.empty();
    answers.clear();
    pollEnds = now + timeout / 4;
    electionDue = now + timeout / 2 + random.nextLong(timeout / 2);
    sendToAll(Kind.POLL, term() + 1, now);
  }

  private void concludePoll(final long now) {
    phase = Phase.FOLLOWING;
    if (canStand()) {
      startVote(now);
    }
  }

  private boolean canStand() {
    final DataPosition own = host.position();
    if (own.term() == 0) {
      return canStartGroup(own);
    }
    if (!isMajority(countGranted())) {
      return false;
    }
    final boolean outranked =
        answers.values().stream().anyMatch(answer -> answer.position().compareTo(own) > 0);
    // A better candidate usually wins next. If it cannot, any winner beats having none.
    return !outranked || ++roundsOutranked > ROUNDS_LEFT_TO_BETTER_CANDIDATES;
  }

  /**
   * The first election decides whose data everybody gets. That takes every member, as one that is
   * still starting could be the only one with data.
   */
  private boolean canStartGroup(final DataPosition own) {
    if (countGranted() < others.size()) {
      return false;
    }
    final boolean conflict =
        own.hasData() && answers.values().stream().anyMatch(answer -> answer.position().hasData());
    if (conflict && !reportedConflict) {
      reportedConflict = true;
      LOG.error(
          "Several members of this new group hold data. Empty all but one to choose whose data to"
              + " keep");
    }
    return !conflict;
  }

  private void startVote(final long now) {
    save(new Ballot(term() + 1, Optional.of(self)));
    phase = Phase.VOTING;
    answers.clear();
    sendToAll(Kind.VOTE, term(), now);
  }

  private void startLeading(final long now) {
    phase = Phase.LEADING;
    leader = Optional.of(self);
    leased = false;
    confirmations.clear();
    roundsOutranked = 0;
    LOG.info("Elected as the primary in term {}", term());
    host.lead(term());
    sendHeartbeats(now);
  }

  private void sendHeartbeats(final long now) {
    nextHeartbeat = now + timeout / HEARTBEATS_PER_TIMEOUT;
    sendToAll(Kind.HEARTBEAT, term(), now);
  }

  private void sendToAll(final Kind kind, final long term, final long now) {
    others.forEach(member -> host.send(member, new Message(kind, term, now)));
  }

  /** The lease counts from when the messages were sent, which is before anyone received them. */
  private void extendLease() {
    final int needed = (others.size() + 1) / 2;
    if (confirmations.size() < needed) {
      return;
    }
    final Comparator<Long> latestFirst = (a, b) -> Long.signum(b - a);
    final long confirmedSince =
        confirmations.values().stream().sorted(latestFirst).skip(needed - 1L).findFirst().get();
    leaseEnds = confirmedSince + (long) (timeout * LEASE_SHARE);
    leased = true;
  }

  private boolean vote(
      final Address sender, final long term, final DataPosition position, final long now) {
    if (term < term() || !isFreeToVote(now)) {
      return false;
    }
    if (term > term()) {
      moveTo(term);
    }
    final boolean available = ballot.votedFor().map(sender::equals).orElse(true);
    if (!available || !isRecentEnough(position)) {
      return false;
    }
    save(new Ballot(term, Optional.of(sender)));
    electionDue = now + timeout + random.nextLong(timeout / 2);
    return true;
  }

  private boolean confirm(final Address sender, final long term, final long now) {
    if (term < term()) {
      return false;
    }
    final boolean isNews = term > term() || !leader.equals(Optional.of(sender));
    if (term > term()) {
      moveTo(term);
    }
    phase = Phase.FOLLOWING;
    leader = Optional.of(sender);
    roundsOutranked = 0;
    heard(now);
    if (isNews) {
      LOG.info("{} is the primary in term {}", sender, term);
      host.follow(sender);
    }
    return true;
  }

  private void heard(final long now) {
    lastHeard = now;
    electionDue = now + timeout + random.nextLong(timeout / 2);
  }

  private boolean isFreeToVote(final long now) {
    return phase == Phase.LEADING ? !mayWrite(now) : now - lastHeard >= timeout;
  }

  private boolean isRecentEnough(final DataPosition candidate) {
    return candidate.compareTo(host.position()) >= 0;
  }

  private void moveTo(final long term) {
    save(new Ballot(term, Optional.empty()));
    final boolean wasLeading = phase == Phase.LEADING;
    phase = Phase.FOLLOWING;
    leader = Optional.empty();
    leased = false;
    if (wasLeading) {
      LOG.warn("No longer the primary, as term {} has begun", term);
      host.stepDown();
    }
  }

  private void save(final Ballot next) {
    if (!next.equals(ballot)) {
      host.save(next);
      ballot = next;
    }
  }

  private int countGranted() {
    return (int) answers.values().stream().filter(Answer::granted).count();
  }

  /** Counts this member as well. */
  private boolean isMajority(final int otherMembers) {
    return otherMembers + 1 > (others.size() + 1) / 2;
  }
}
