package io.github.ghiloufibg.muninn.server;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.core.exception.MuninnCommandException;
import io.github.ghiloufibg.muninn.core.exception.MuninnPersistenceException;
import io.github.ghiloufibg.muninn.core.exception.MuninnTypeException;
import io.github.ghiloufibg.muninn.protocol.Resp;
import io.github.ghiloufibg.muninn.protocol.command.ChangesData;
import io.github.ghiloufibg.muninn.protocol.command.GrowsMemory;
import io.github.ghiloufibg.muninn.server.CommandEngine.Request;
import io.github.ghiloufibg.muninn.store.ChangeListener;
import io.github.ghiloufibg.muninn.store.Evictor;
import io.github.ghiloufibg.muninn.store.Keyspace;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Runs commands against the keyspace and logs what they changed. */
final class CommandExecutor {

  private static final Logger LOG = LoggerFactory.getLogger(CommandExecutor.class);
  private static final Bytes DEL = Bytes.of("DEL");
  private static final List<Bytes> MULTI = List.of(Bytes.of("MULTI"));
  private static final List<Bytes> EXEC = List.of(Bytes.of("EXEC"));

  private final Keyspace keyspace;
  private final CommandDispatcher dispatcher;
  private final Propagation propagation;
  private final MutationLog mutationLog;
  private final Evictor evictor;
  private final KeyspaceNotifier notifier;

  private boolean groupingLog;
  private boolean groupStarted;
  private long expiredKeys;
  private long evictedKeys;

  CommandExecutor(
      final Keyspace keyspace,
      final CommandDispatcher dispatcher,
      final Propagation propagation,
      final MutationLog mutationLog,
      final Evictor evictor,
      final KeyspaceNotifier notifier) {
    this.keyspace = keyspace;
    this.dispatcher = dispatcher;
    this.propagation = propagation;
    this.mutationLog = mutationLog;
    this.evictor = evictor;
    this.notifier = notifier;
  }

  Resp execute(final Session session, final Request request) {
    return orError(
        () -> {
          admit(List.of(request));
          return executeAdmitted(session, request);
        });
  }

  /**
   * Runs commands as one unit. Memory and log checks happen once, up front, so they can only refuse
   * all of them. A command that fails does not stop the ones after it, as in Redis.
   */
  Resp executeTogether(final Session session, final List<Request> requests) {
    admit(requests);
    final List<Resp> replies = new ArrayList<>(requests.size());
    groupingLog = true;
    for (final Request request : requests) {
      replies.add(orError(() -> executeAdmitted(session, request)));
    }
    groupingLog = false;
    if (groupStarted) {
      mutationLog.append(session.database(), EXEC);
      groupStarted = false;
    }
    return new Resp.ArrayReply(replies);
  }

  long expiredKeys() {
    return expiredKeys;
  }

  long evictedKeys() {
    return evictedKeys;
  }

  static Resp orError(final Supplier<Resp> action) {
    try {
      return action.get();
    } catch (final MuninnCommandException error) {
      return toReply(error);
    } catch (final MuninnTypeException error) {
      return Resp.error("WRONGTYPE", error.getMessage());
    } catch (final MuninnPersistenceException error) {
      return Resp.error("ERR", error.getMessage());
    } catch (final RuntimeException failure) {
      LOG.error("Command failed unexpectedly", failure);
      return Resp.error("ERR", "internal error");
    }
  }

  static Resp toReply(final MuninnCommandException error) {
    return Resp.error(error.code(), error.getMessage());
  }

  private void admit(final List<Request> requests) {
    if (!evictor.makeRoom()
        && requests.stream().anyMatch(request -> request.command() instanceof GrowsMemory)) {
      throw new MuninnCommandException(
          "OOM", "command not allowed when used memory > 'maxmemory'.");
    }
    if (!mutationLog.isWritable()
        && requests.stream().anyMatch(request -> request.command() instanceof ChangesData)) {
      throw new MuninnCommandException(
          "MISCONF", "the append-only file cannot be written, so changes are refused");
    }
  }

  private Resp executeAdmitted(final Session session, final Request request) {
    final long mutationsBefore = keyspace.mutations();
    final int database = session.database();
    notifier.nowRunning(request.command());
    try {
      return dispatcher.dispatch(session, request.command());
    } finally {
      // Also after a failure, so that whatever it did change reaches the log.
      final List<Bytes> logged = propagation.take(request.arguments());
      if (keyspace.mutations() != mutationsBefore) {
        log(database, logged);
      }
    }
  }

  void onChange(final int database, final Bytes key, final ChangeListener.Change change) {
    switch (change) {
      case EXPIRED -> {
        expiredKeys++;
        log(database, List.of(DEL, key));
      }
      case EVICTED -> {
        evictedKeys++;
        log(database, List.of(DEL, key));
      }
      default -> {
        // Logged as the command that made the change.
      }
    }
  }

  private void log(final int database, final List<Bytes> command) {
    if (groupingLog && !groupStarted) {
      mutationLog.append(database, MULTI);
      groupStarted = true;
    }
    mutationLog.append(database, command);
  }
}
