package io.github.ghiloufibg.muninn.protocol.command;

/** A parsed command whose arguments are already validated. */
public sealed interface Command
    permits ConnectionCommand,
        ServerCommand,
        ReplicationCommand,
        TransactionCommand,
        SubscriptionCommand,
        KeyCommand,
        StringCommand,
        ListCommand,
        HashCommand,
        SetCommand,
        SortedSetCommand,
        StreamCommand,
        BitmapCommand,
        HyperLogLogCommand,
        GeoCommand,
        ClientCommand {}
