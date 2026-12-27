package io.github.ghiloufibg.muninn.server;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.core.exception.MuninnCommandException;
import io.github.ghiloufibg.muninn.core.exception.MuninnTypeException;
import io.github.ghiloufibg.muninn.protocol.Resp;
import io.github.ghiloufibg.muninn.protocol.command.Command;
import io.github.ghiloufibg.muninn.protocol.command.ConnectionCommand;
import io.github.ghiloufibg.muninn.store.Keyspace;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Applies client requests to the keyspace. Every method runs on the execution thread. */
final class CommandEngine {

  private static final Logger LOG = LoggerFactory.getLogger(CommandEngine.class);

  /** A parsed command along with the arguments it was parsed from. */
  record Request(Command command, List<Bytes> arguments) {}

  private final CommandDispatcher dispatcher;
  private final Set<Session> sessions = new LinkedHashSet<>();
  private final List<Runnable> deliveries = new ArrayList<>();

  CommandEngine(final Keyspace keyspace) {
    this.dispatcher = new CommandDispatcher(keyspace);
  }

  void connect(final Session session) {
    sessions.add(session);
  }

  void disconnect(final Session session) {
    sessions.remove(session);
    session.markClosing();
    deliveries.add(session.replies()::closeAfterReplies);
  }

  void handle(final Session session, final Request request) {
    if (session.isClosing()) {
      return;
    }
    reply(session, execute(session, request));
    if (request.command() instanceof ConnectionCommand.Quit) {
      disconnect(session);
    }
  }

  /** Answers a request that did not parse, in order with the replies before it. */
  void reject(final Session session, final MuninnCommandException error) {
    if (!session.isClosing()) {
      reply(session, toReply(error));
    }
  }

  void rejectProtocol(final Session session, final String message) {
    if (!session.isClosing()) {
      reply(session, Resp.error("ERR", "Protocol error: " + message));
      disconnect(session);
    }
  }

  /** Replies are released only here, so that later durability work can run before them. */
  void endBatch() {
    deliveries.forEach(Runnable::run);
    deliveries.clear();
  }

  void close() {
    List.copyOf(sessions).forEach(this::disconnect);
    endBatch();
  }

  private Resp execute(final Session session, final Request request) {
    try {
      return dispatcher.dispatch(session, request.command());
    } catch (final MuninnCommandException error) {
      return toReply(error);
    } catch (final MuninnTypeException error) {
      return Resp.error("WRONGTYPE", error.getMessage());
    } catch (final RuntimeException failure) {
      LOG.error("Command failed unexpectedly", failure);
      return Resp.error("ERR", "internal error");
    }
  }

  private void reply(final Session session, final Resp reply) {
    deliveries.add(() -> session.replies().reply(reply));
  }

  private static Resp toReply(final MuninnCommandException error) {
    return Resp.error(error.code(), error.getMessage());
  }
}
