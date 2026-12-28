package io.github.ghiloufibg.muninn.server;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.core.exception.MuninnCommandException;
import io.github.ghiloufibg.muninn.protocol.ProtocolVersion;
import io.github.ghiloufibg.muninn.protocol.Resp;
import io.github.ghiloufibg.muninn.protocol.command.ClientCommand;
import io.github.ghiloufibg.muninn.protocol.command.ClientCommand.ClientType;
import io.github.ghiloufibg.muninn.protocol.command.SubscriptionCommand.Kind;
import java.time.Duration;
import java.time.InstantSource;
import java.util.Collection;
import java.util.List;
import java.util.stream.Collectors;

final class ClientCommands {

  /** What the engine does to its clients. */
  interface Host {

    Collection<Session> sessions();

    boolean isReplica(Session session);

    boolean isBlocked(Session session);

    /** Returns whether the client was waiting for something. */
    boolean unblock(Session session, boolean withError);

    /** Disconnects at once, without delivering what the client has yet to receive. */
    void kill(Session session);

    void pause(Duration duration, boolean onlyWrites);

    void unpause();
  }

  private final Host host;
  private final InstantSource clock;

  ClientCommands(final Host host, final InstantSource clock) {
    this.host = host;
    this.clock = clock;
  }

  Resp execute(final Session session, final ClientCommand command) {
    return switch (command) {
      case ClientCommand.Id _ -> Resp.integer(session.id());
      case ClientCommand.GetName _ ->
          session.name().length() == 0 ? Resp.NullReply.BULK : Resp.bulk(session.name());
      case ClientCommand.SetName naming -> {
        session.rename(naming.name());
        yield Resp.OK;
      }
      case ClientCommand.SetLibraryName library -> {
        session.setLibraryName(library.name());
        yield Resp.OK;
      }
      case ClientCommand.SetLibraryVersion library -> {
        session.setLibraryVersion(library.version());
        yield Resp.OK;
      }
      case ClientCommand.Info _ -> new Resp.TextReply(Bytes.of(describe(session)));
      case ClientCommand.ListClients list ->
          new Resp.TextReply(
              Bytes.of(
                  host.sessions().stream()
                      .filter(each -> list.ids().map(ids -> ids.contains(each.id())).orElse(true))
                      .filter(each -> list.type().map(typeOf(each)::equals).orElse(true))
                      .map(this::describe)
                      .collect(Collectors.joining())));
      case ClientCommand.KillAddress kill -> {
        final List<Session> targets =
            host.sessions().stream().filter(each -> each.address().equals(kill.address())).toList();
        if (targets.isEmpty()) {
          throw new MuninnCommandException("No such client");
        }
        kill(session, targets);
        yield Resp.OK;
      }
      case ClientCommand.Kill kill -> {
        final List<Session> targets =
            host.sessions().stream().filter(each -> isMeant(each, session, kill)).toList();
        kill(session, targets);
        yield Resp.integer(targets.size());
      }
      case ClientCommand.Pause pause -> {
        host.pause(pause.duration(), pause.onlyWrites());
        yield Resp.OK;
      }
      case ClientCommand.Unpause _ -> {
        host.unpause();
        yield Resp.OK;
      }
      case ClientCommand.Reply reply -> {
        session.setReplyMode(reply.mode());
        yield Resp.OK;
      }
      case ClientCommand.Unblock unblock ->
          Resp.integer(
              host.sessions().stream()
                  .filter(each -> each.id() == unblock.id())
                  .findFirst()
                  .filter(target -> host.unblock(target, unblock.withError()))
                  .isPresent());
      case ClientCommand.ProtectFromEviction protect -> {
        session.protectFromEviction(protect.enabled());
        yield Resp.OK;
      }
      case ClientCommand.ReadUnnoticed unnoticed -> {
        session.readUnnoticed(unnoticed.enabled());
        yield Resp.OK;
      }
    };
  }

  /** The client that asks still gets its reply. */
  private void kill(final Session self, final List<Session> targets) {
    for (final Session target : targets) {
      if (target == self) {
        self.closeAfterThisRequest();
      } else {
        host.kill(target);
      }
    }
  }

  private boolean isMeant(
      final Session candidate, final Session self, final ClientCommand.Kill filter) {
    return !(filter.skipSelf() && candidate == self)
        && (filter.id().isEmpty() || filter.id().getAsLong() == candidate.id())
        && filter.address().map(candidate.address()::equals).orElse(true)
        && filter.localAddress().map(candidate.localAddress()::equals).orElse(true)
        && filter.type().map(typeOf(candidate)::equals).orElse(true)
        && (filter.minimumAgeSeconds().isEmpty()
            || secondsSince(candidate.connectedAt()) >= filter.minimumAgeSeconds().getAsLong());
  }

  private ClientType typeOf(final Session session) {
    if (host.isReplica(session)) {
      return ClientType.REPLICA;
    }
    return session.subscriptionCount() > 0 ? ClientType.SUBSCRIBER : ClientType.NORMAL;
  }

  private String describe(final Session session) {
    return "id=%d addr=%s laddr=%s name=%s age=%d idle=%d flags=%s db=%d sub=%d psub=%d multi=%d watch=%d cmd=%s user=default resp=%d lib-name=%s lib-ver=%s\n"
        .formatted(
            session.id(),
            session.address(),
            session.localAddress(),
            session.name(),
            secondsSince(session.connectedAt()),
            secondsSince(session.lastActiveAt()),
            flags(session),
            session.database(),
            session.subscriptions(Kind.CHANNEL).size(),
            session.subscriptions(Kind.PATTERN).size(),
            session.isInTransaction() ? session.transaction().requests().size() : -1,
            session.watchedVersions().size(),
            session.lastCommand(),
            session.protocol() == ProtocolVersion.RESP3 ? 3 : 2,
            session.libraryName(),
            session.libraryVersion());
  }

  private long secondsSince(final long epochMillis) {
    return Math.max(0, clock.millis() - epochMillis) / 1_000;
  }

  private String flags(final Session session) {
    final StringBuilder flags = new StringBuilder();
    if (host.isReplica(session)) {
      flags.append('S');
    }
    if (session.subscriptionCount() > 0) {
      flags.append('P');
    }
    if (session.isInTransaction()) {
      flags.append('x');
    }
    if (host.isBlocked(session)) {
      flags.append('b');
    }
    if (session.isProtectedFromEviction()) {
      flags.append('e');
    }
    if (session.isReadingUnnoticed()) {
      flags.append('T');
    }
    return flags.isEmpty() ? "N" : flags.toString();
  }
}
