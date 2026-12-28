package io.github.ghiloufibg.muninn.server;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;

/** Clients waiting until enough replicas have received what was written before. */
final class ReplicaWaiters {

  record Waiter(Session session, long offset, int replicas, OptionalLong deadline) {

    private boolean isTimedOut(final long now) {
      return deadline.isPresent() && deadline.getAsLong() - now <= 0;
    }
  }

  private final Map<Session, Waiter> waiters = new LinkedHashMap<>();

  void add(
      final Session session,
      final long offset,
      final int replicas,
      final Optional<Duration> timeout,
      final long now) {
    final OptionalLong deadline =
        timeout.stream().mapToLong(duration -> now + duration.toNanos()).findFirst();
    waiters.put(session, new Waiter(session, offset, replicas, deadline));
  }

  boolean isWaiting(final Session session) {
    return !waiters.isEmpty() && waiters.containsKey(session);
  }

  OptionalLong offsetOf(final Session session) {
    final Waiter waiter = waiters.get(session);
    return waiter == null ? OptionalLong.empty() : OptionalLong.of(waiter.offset());
  }

  void remove(final Session session) {
    waiters.remove(session);
  }

  /** A copy, so that waiters can be removed while going through it. */
  List<Waiter> all() {
    return List.copyOf(waiters.values());
  }

  List<Waiter> timedOut(final long now) {
    return waiters.values().stream().filter(waiter -> waiter.isTimedOut(now)).toList();
  }

  OptionalLong nextDeadline() {
    return waiters.values().stream()
        .flatMapToLong(waiter -> waiter.deadline().stream())
        .reduce((left, right) -> left - right <= 0 ? left : right);
  }

  int size() {
    return waiters.size();
  }
}
