package io.github.ghiloufibg.muninn.protocol.command;

/** A parsed command whose arguments are already validated. */
public sealed interface Command
    permits ConnectionCommand,
        ServerCommand,
        TransactionCommand,
        KeyCommand,
        StringCommand,
        ListCommand,
        HashCommand,
        SetCommand,
        SortedSetCommand {}
