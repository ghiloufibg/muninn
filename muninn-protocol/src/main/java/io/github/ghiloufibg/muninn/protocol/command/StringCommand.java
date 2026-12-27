package io.github.ghiloufibg.muninn.protocol.command;

import io.github.ghiloufibg.muninn.core.Bytes;

public sealed interface StringCommand extends Command {

  record Get(Bytes key) implements StringCommand {}

  record Set(Bytes key, Bytes value) implements StringCommand {}
}
