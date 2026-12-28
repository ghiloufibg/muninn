package io.github.ghiloufibg.muninn.server;

import io.github.ghiloufibg.muninn.protocol.command.ChangesData;
import io.github.ghiloufibg.muninn.protocol.command.ClientCommand;
import io.github.ghiloufibg.muninn.protocol.command.Command;
import io.github.ghiloufibg.muninn.protocol.command.ReplicationCommand;
import io.github.ghiloufibg.muninn.protocol.command.ServerCommand;
import io.github.ghiloufibg.muninn.protocol.command.TransactionCommand;
import io.github.ghiloufibg.muninn.server.CommandEngine.Request;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.OptionalLong;

/** Holds back requests for a while. Clients notice only that their replies take longer. */
final class ClientPause {

  private final Map<Session, Request> held = new LinkedHashMap<>();
  private boolean active;
  private boolean onlyWrites;
  private long deadline;

  /** Never shortens or weakens a pause that is still going on. */
  void begin(final long newDeadline, final boolean onlyForWrites) {
    onlyWrites = onlyForWrites && (!active || onlyWrites);
    deadline = active && deadline - newDeadline > 0 ? deadline : newDeadline;
    active = true;
  }

  void end() {
    active = false;
  }

  boolean isActive() {
    return active;
  }

  /** Returns whether that was the case. */
  boolean endIfOver(final long now) {
    if (!active || deadline - now > 0) {
      return false;
    }
    end();
    return true;
  }

  OptionalLong nextDeadline() {
    return active ? OptionalLong.of(deadline) : OptionalLong.empty();
  }

  boolean appliesTo(final Session session, final Command command) {
    return active
        && !isExempt(command)
        && (!onlyWrites
            || isWrite(command)
            || command instanceof TransactionCommand.Exec
                && session.isInTransaction()
                && session.transaction().requests().stream()
                    .anyMatch(request -> isWrite(request.command())));
  }

  /** Servers keep in touch, and there has to be a way to end the pause. */
  private static boolean isExempt(final Command command) {
    return command instanceof ClientCommand.Unpause
        || command instanceof ReplicationCommand.Synchronize
        || command instanceof ReplicationCommand.MemberMessage;
  }

  private static boolean isWrite(final Command command) {
    return command instanceof ChangesData || command instanceof ServerCommand.Publish;
  }

  void hold(final Session session, final Request request) {
    held.put(session, request);
  }

  boolean isHolding(final Session session) {
    return !held.isEmpty() && held.containsKey(session);
  }

  void forget(final Session session) {
    held.remove(session);
  }

  /** Tells whether the pause is over, but clients still wait for their turn. */
  boolean hasReleased() {
    return !active && !held.isEmpty();
  }

  /** The client that has waited longest. */
  Map.Entry<Session, Request> nextReleased() {
    final Map.Entry<Session, Request> next = held.entrySet().iterator().next();
    return Map.entry(next.getKey(), held.remove(next.getKey()));
  }
}
