package io.github.ghiloufibg.muninn.server;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.core.exception.MuninnCommandException;
import io.github.ghiloufibg.muninn.protocol.Resp;
import io.github.ghiloufibg.muninn.protocol.command.NotInTransactions;
import io.github.ghiloufibg.muninn.protocol.command.TransactionCommand;
import io.github.ghiloufibg.muninn.server.CommandEngine.Request;
import io.github.ghiloufibg.muninn.store.Keyspace;

/**
 * MULTI, EXEC and optimistic locking. The queued commands run back to back on the execution thread,
 * so isolation needs no locks. WATCH compares key versions, which change on every write.
 */
final class Transactions {

  private static final Resp QUEUED = new Resp.SimpleString("QUEUED");

  private final Keyspace keyspace;
  private final CommandExecutor executor;

  Transactions(final Keyspace keyspace, final CommandExecutor executor) {
    this.keyspace = keyspace;
    this.executor = executor;
  }

  Resp queue(final Session session, final Request request) {
    if (request.command() instanceof NotInTransactions) {
      session.transaction().markBroken();
      throw new MuninnCommandException("Command not allowed inside a transaction");
    }
    session.transaction().queue(request);
    return QUEUED;
  }

  Resp execute(final Session session, final TransactionCommand command) {
    return switch (command) {
      case TransactionCommand.Multi _ -> {
        if (session.isInTransaction()) {
          throw new MuninnCommandException("MULTI calls can not be nested");
        }
        session.beginTransaction();
        yield Resp.OK;
      }
      case TransactionCommand.Exec _ -> exec(session);
      case TransactionCommand.Discard _ -> {
        requireTransaction(session, "DISCARD");
        session.endTransaction();
        yield Resp.OK;
      }
      case TransactionCommand.Watch watch -> {
        if (session.isInTransaction()) {
          throw new MuninnCommandException("WATCH inside MULTI is not allowed");
        }
        for (final Bytes key : watch.keys()) {
          session.watch(key, keyspace.db(session.database()).versionOf(key));
        }
        yield Resp.OK;
      }
      case TransactionCommand.Unwatch _ -> {
        session.unwatchAll();
        yield Resp.OK;
      }
    };
  }

  private Resp exec(final Session session) {
    requireTransaction(session, "EXEC");
    final Transaction transaction = session.transaction();
    final boolean watchedKeyChanged =
        session.watchedVersions().entrySet().stream()
            .anyMatch(
                entry -> {
                  final Session.WatchedKey watched = entry.getKey();
                  return keyspace.db(watched.database()).versionOf(watched.key())
                      != entry.getValue();
                });
    session.endTransaction();
    if (transaction.isBroken()) {
      throw new MuninnCommandException(
          "EXECABORT", "Transaction discarded because of previous errors.");
    }
    if (watchedKeyChanged) {
      return Resp.NullReply.ARRAY;
    }
    return executor.executeTogether(session, transaction.requests());
  }

  private static void requireTransaction(final Session session, final String command) {
    if (!session.isInTransaction()) {
      throw new MuninnCommandException(command + " without MULTI");
    }
  }
}
