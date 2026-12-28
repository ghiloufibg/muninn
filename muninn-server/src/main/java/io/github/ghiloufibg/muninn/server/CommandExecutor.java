package io.github.ghiloufibg.muninn.server;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.core.exception.MuninnCommandException;
import io.github.ghiloufibg.muninn.core.exception.MuninnPersistenceException;
import io.github.ghiloufibg.muninn.core.exception.MuninnProtocolException;
import io.github.ghiloufibg.muninn.core.exception.MuninnTypeException;
import io.github.ghiloufibg.muninn.protocol.Resp;
import io.github.ghiloufibg.muninn.protocol.command.ChangesData;
import io.github.ghiloufibg.muninn.protocol.command.GrowsMemory;
import io.github.ghiloufibg.muninn.protocol.command.KeyCommand;
import io.github.ghiloufibg.muninn.protocol.command.ReplicationCommand;
import io.github.ghiloufibg.muninn.protocol.command.ServerCommand;
import io.github.ghiloufibg.muninn.server.CommandEngine.Request;
import io.github.ghiloufibg.muninn.store.ChangeListener;
import io.github.ghiloufibg.muninn.store.Evictor;
import io.github.ghiloufibg.muninn.store.Keyspace;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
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
  private final ReplicationFeed feed;
  private final SlowLog slowLog;
  private final LongSupplier nanoTime;

  private boolean readOnly;
  private boolean holding;
  private BooleanSupplier hasQuorum = () -> true;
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
      final KeyspaceNotifier notifier,
      final ReplicationFeed feed,
      final SlowLog slowLog,
      final LongSupplier nanoTime) {
    this.slowLog = slowLog;
    this.nanoTime = nanoTime;
    this.feed = feed;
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
    return executeGroup(session, requests);
  }

  private Resp executeGroup(final Session session, final List<Request> requests) {
    final List<Resp> replies = new ArrayList<>(requests.size());
    groupingLog = true;
    for (final Request request : requests) {
      replies.add(orError(() -> executeAdmitted(session, request)));
    }
    groupingLog = false;
    if (groupStarted) {
      record(session.database(), EXEC);
      groupStarted = false;
    }
    return new Resp.ArrayReply(replies);
  }

  /** While read-only, clients cannot change anything, and nothing is evicted either. */
  void setReadOnly(final boolean isReadOnly) {
    readOnly = isReadOnly;
  }

  /** While held, no key is removed that a client did not ask to remove. */
  void holdRemovals(final boolean held) {
    holding = held;
    keyspace.holdExpiry(held);
  }

  /** Runs what a primary has already run, where every command must succeed as it did there. */
  void repeat(final Session session, final List<Request> requests) {
    final Resp reply =
        requests.size() == 1
            ? orError(() -> executeAdmitted(session, requests.getFirst()))
            : executeGroup(session, requests);
    final List<Resp> replies =
        reply instanceof Resp.ArrayReply group && requests.size() > 1
            ? group.elements()
            : List.of(reply);
    for (final Resp each : replies) {
      if (each instanceof Resp.ErrorReply error) {
        throw new MuninnProtocolException("a replicated command failed: " + error.message());
      }
    }
  }

  /** Changes the keyspace without announcing it key by key. */
  void withoutEvents(final Runnable action) {
    notifier.nowRunning(null);
    action.run();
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

  /** Asked before every change made for a client. */
  void requireQuorum(final BooleanSupplier quorum) {
    hasQuorum = quorum;
  }

  private int countUpToDateReplicas() {
    if (readOnly) {
      throw new MuninnCommandException("WAIT cannot be used with replica instances.");
    }
    return feed.countAcknowledged(feed.offset());
  }

  private void admit(final List<Request> requests) {
    if (readOnly) {
      if (requests.stream().anyMatch(request -> request.command() instanceof ChangesData)) {
        throw new MuninnCommandException(
            "READONLY", "You can't write against a read only replica.");
      }
      return;
    }
    if (requests.stream().anyMatch(request -> request.command() instanceof ChangesData)
        && !hasQuorum.getAsBoolean()) {
      throw new MuninnCommandException(
          "NOQUORUM", "Writes are refused until a majority of the servers can be reached.");
    }
    if (!holding
        && !evictor.makeRoom()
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
    keyspace.noticeReads(
        !session.isReadingUnnoticed() || request.command() instanceof KeyCommand.Touch);
    final long start = nanoTime.getAsLong();
    try {
      if (request.command() instanceof ReplicationCommand.Wait) {
        return Resp.integer(countUpToDateReplicas());
      }
      return dispatcher.dispatch(session, request.command());
    } finally {
      slowLog.record(
          session, request.arguments(), nanoTime.getAsLong() - start, keyspace.clock().millis());
      // Also after a failure, so that whatever it did change reaches the log.
      final List<List<Bytes>> logged = propagation.take(request.arguments());
      if (keyspace.mutations() != mutationsBefore) {
        logged.forEach(command -> log(database, command));
      } else if (request.command() instanceof ServerCommand.Publish) {
        logged.forEach(command -> feed.append(database, command));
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
      record(database, MULTI);
      groupStarted = true;
    }
    record(database, command);
  }

  private void record(final int database, final List<Bytes> command) {
    mutationLog.append(database, command);
    feed.append(database, command);
  }
}
