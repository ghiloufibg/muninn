package io.github.ghiloufibg.muninn.protocol.command;

import io.github.ghiloufibg.muninn.core.Bytes;
import java.util.List;

/** Commands that start or stop receiving published messages. Each name gets its own reply. */
public sealed interface SubscriptionCommand extends Command, NotInTransactions {

  enum Kind {
    CHANNEL,
    PATTERN
  }

  record Subscribe(Kind kind, List<Bytes> names) implements SubscriptionCommand {}

  /** Without names, every subscription of that kind ends. */
  record Unsubscribe(Kind kind, List<Bytes> names) implements SubscriptionCommand {}
}
