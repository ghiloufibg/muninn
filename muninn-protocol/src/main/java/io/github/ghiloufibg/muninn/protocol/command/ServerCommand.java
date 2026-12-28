package io.github.ghiloufibg.muninn.protocol.command;

import io.github.ghiloufibg.muninn.core.Bytes;
import java.util.List;
import java.util.Optional;

public sealed interface ServerCommand extends Command {

  record DbSize() implements ServerCommand {}

  record FlushDb() implements ServerCommand, ChangesData {}

  record FlushAll() implements ServerCommand, ChangesData {}

  record Info(Optional<String> section) implements ServerCommand {}

  record ConfigGet(List<Bytes> patterns) implements ServerCommand {}

  record ConfigSet(String name, String value) implements ServerCommand {}

  record Save(boolean inBackground) implements ServerCommand, NotInTransactions {}

  record RewriteLog() implements ServerCommand, NotInTransactions {}

  record Publish(Bytes channel, Bytes message) implements ServerCommand {}

  enum SaveMode {
    IF_CONFIGURED,
    ALWAYS,
    NEVER
  }

  record Shutdown(SaveMode saveMode) implements ServerCommand, NotInTransactions {}

  record LastSave() implements ServerCommand {}

  record SlowLogGet(long count) implements ServerCommand {}

  record SlowLogLength() implements ServerCommand {}

  record SlowLogReset() implements ServerCommand {}

  /** Clients such as redis-cli probe this on connect; Muninn publishes no command table. */
  record DescribeCommands() implements ServerCommand {}
}
