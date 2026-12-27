package io.github.ghiloufibg.muninn.server;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.protocol.command.MayBlock;
import java.time.Duration;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.SequencedSet;
import java.util.TreeSet;

/**
 * Clients waiting for a list or stream to fill. Waiting costs no thread: a write to a waited-for
 * key marks it ready, and the engine then serves that key's clients, longest waiting first.
 */
final class BlockedClients {

  record DbKey(int database, Bytes key) {}

  /** One blocked call. Compared by identity, as each call waits once. */
  static final class Waiter {
    private final Session session;
    private final MayBlock command;
    private final long sequence;
    private final long deadline;

    private Waiter(
        final Session session, final MayBlock command, final long sequence, final long deadline) {
      this.session = session;
      this.command = command;
      this.sequence = sequence;
      this.deadline = deadline;
    }

    Session session() {
      return session;
    }

    MayBlock command() {
      return command;
    }

    private List<DbKey> keys() {
      return command.keys().stream().map(key -> new DbKey(session.database(), key)).toList();
    }
  }

  // Nano times may overflow, so they are compared by their difference.
  private static final Comparator<Waiter> BY_DEADLINE =
      (left, right) -> {
        final int order = Long.signum(left.deadline - right.deadline);
        return order != 0 ? order : Long.compare(left.sequence, right.sequence);
      };

  private final Map<DbKey, SequencedSet<Waiter>> waiting = new HashMap<>();
  private final Map<Session, Waiter> bySession = new HashMap<>();
  private final TreeSet<Waiter> withDeadline = new TreeSet<>(BY_DEADLINE);
  private final SequencedSet<DbKey> ready = new LinkedHashSet<>();
  private long lastSequence;

  void block(final Session session, final MayBlock command, final long now) {
    final long deadline = now + command.timeout().map(Duration::toNanos).orElse(0L);
    final Waiter waiter = new Waiter(session, command, ++lastSequence, deadline);
    bySession.put(session, waiter);
    waiter
        .keys()
        .forEach(key -> waiting.computeIfAbsent(key, _ -> new LinkedHashSet<>()).add(waiter));
    if (command.timeout().isPresent()) {
      withDeadline.add(waiter);
    }
  }

  boolean isBlocked(final Session session) {
    return bySession.containsKey(session);
  }

  void unblock(final Session session) {
    final Waiter waiter = bySession.remove(session);
    if (waiter == null) {
      return;
    }
    withDeadline.remove(waiter);
    for (final DbKey key : waiter.keys()) {
      final SequencedSet<Waiter> waiters = waiting.get(key);
      // Already gone if the call named the same key twice.
      if (waiters != null) {
        waiters.remove(waiter);
        if (waiters.isEmpty()) {
          waiting.remove(key);
        }
      }
    }
  }

  void markReady(final int database, final Bytes key) {
    if (waiting.isEmpty()) {
      return;
    }
    final DbKey candidate = new DbKey(database, key);
    if (waiting.containsKey(candidate)) {
      ready.add(candidate);
    }
  }

  Optional<DbKey> nextReadyKey() {
    return ready.isEmpty() ? Optional.empty() : Optional.of(ready.removeFirst());
  }

  /** Of those with a command of the given type. */
  Optional<Waiter> longestWaiting(final DbKey key, final Class<? extends MayBlock> type) {
    final SequencedSet<Waiter> waiters = waiting.get(key);
    return waiters == null
        ? Optional.empty()
        : waiters.stream().filter(waiter -> type.isInstance(waiter.command)).findFirst();
  }

  /** A copy, so that waiters can be released while going through it. */
  List<Waiter> allWaiting(final DbKey key, final Class<? extends MayBlock> type) {
    final SequencedSet<Waiter> waiters = waiting.get(key);
    return waiters == null
        ? List.of()
        : waiters.stream().filter(waiter -> type.isInstance(waiter.command)).toList();
  }

  Optional<Waiter> nextTimedOut(final long now) {
    return withDeadline.isEmpty() || withDeadline.getFirst().deadline - now > 0
        ? Optional.empty()
        : Optional.of(withDeadline.getFirst());
  }

  OptionalLong nextDeadline() {
    return withDeadline.isEmpty()
        ? OptionalLong.empty()
        : OptionalLong.of(withDeadline.getFirst().deadline);
  }

  List<Session> sessions() {
    return List.copyOf(bySession.keySet());
  }

  int size() {
    return bySession.size();
  }
}
