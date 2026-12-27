package io.github.ghiloufibg.muninn.protocol.command;

/** A parsed command whose arguments are already validated. */
public sealed interface Command
    permits ConnectionCommand,
        ServerCommand,
        TransactionCommand,
        SubscriptionCommand,
        KeyCommand,
        StringCommand,
        ListCommand,
        HashCommand,
        SetCommand,
        SortedSetCommand {}
