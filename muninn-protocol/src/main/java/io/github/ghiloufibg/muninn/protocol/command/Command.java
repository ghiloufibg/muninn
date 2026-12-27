package io.github.ghiloufibg.muninn.protocol.command;

/** A parsed command whose arguments are already validated. */
public sealed interface Command permits ConnectionCommand, KeyCommand, StringCommand {}
