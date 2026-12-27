package io.github.ghiloufibg.muninn.server;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.core.exception.MuninnCommandException;
import io.github.ghiloufibg.muninn.core.exception.MuninnTypeException;
import io.github.ghiloufibg.muninn.protocol.Resp;
import io.github.ghiloufibg.muninn.protocol.command.Command;
import io.github.ghiloufibg.muninn.protocol.command.ConnectionCommand;
import io.github.ghiloufibg.muninn.store.Db;
import io.github.ghiloufibg.muninn.store.Keyspace;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Applies client requests to the keyspace. Every method runs on the execution thread. */
final class CommandEngine {

  private static final Logger LOG = LoggerFactory.getLogger(CommandEngine.class);

  /** A parsed command along with the arguments it was parsed from. */
  record Request(Command command, List<Bytes> arguments) {}

  private final Keyspace keyspace;
  private final CommandDispatcher dispatcher;
  private final long startedAt;
  private final Set<Session> sessions = new LinkedHashSet<>();
  private final List<Runnable> deliveries = new ArrayList<>();
  private long processedCommands;

  CommandEngine(final Keyspace keyspace) {
    this.keyspace = keyspace;
    this.startedAt = keyspace.clock().millis();
    this.dispatcher = new CommandDispatcher(keyspace, describeServer());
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
    processedCommands++;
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

  private ServerInfo describeServer() {
    final ServerInfo info = new ServerInfo();
    info.addSection(
        "server",
        () ->
            fields(
                "java_version", Runtime.version(),
                "process_id", ProcessHandle.current().pid(),
                "uptime_in_seconds", (keyspace.clock().millis() - startedAt) / 1000));
    info.addSection("clients", () -> fields("connected_clients", sessions.size()));
    info.addSection("memory", () -> fields("used_memory", keyspace.usedBytes()));
    info.addSection("stats", () -> fields("total_commands_processed", processedCommands));
    info.addSection("keyspace", this::describeKeyspace);
    return info;
  }

  private Map<String, Object> describeKeyspace() {
    final Map<String, Object> fields = new LinkedHashMap<>();
    for (final Db db : keyspace.databases()) {
      if (db.size() > 0) {
        fields.put("db" + db.index(), "keys=" + db.size());
      }
    }
    return fields;
  }

  private static Map<String, Object> fields(final Object... namesAndValues) {
    final Map<String, Object> fields = new LinkedHashMap<>();
    for (int i = 0; i < namesAndValues.length; i += 2) {
      fields.put((String) namesAndValues[i], namesAndValues[i + 1]);
    }
    return fields;
  }

  private static Resp toReply(final MuninnCommandException error) {
    return Resp.error(error.code(), error.getMessage());
  }
}
