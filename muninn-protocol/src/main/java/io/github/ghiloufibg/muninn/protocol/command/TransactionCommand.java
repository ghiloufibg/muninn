package io.github.ghiloufibg.muninn.protocol.command;

import io.github.ghiloufibg.muninn.core.Bytes;
import java.util.List;

/** Commands that control a transaction. They run at once, even while others are being queued. */
public sealed interface TransactionCommand extends Command {

  record Multi() implements TransactionCommand {}

  record Exec() implements TransactionCommand {}

  record Discard() implements TransactionCommand {}

  record Watch(List<Bytes> keys) implements TransactionCommand {}

  record Unwatch() implements TransactionCommand {}
}
