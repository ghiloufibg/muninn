package io.github.ghiloufibg.muninn.server;

import io.github.ghiloufibg.muninn.protocol.command.ReplicationCommand.Address;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Optional;

/**
 * Settings for both sides of replication.
 *
 * @param trustedCertificates a PEM file, needed only if the JVM does not trust the primary anyway
 * @param maxOutputBytes how far a replica may fall behind before it is disconnected
 */
public record ReplicationConfig(
    Optional<Address> primary,
    String password,
    boolean encrypted,
    Optional<Path> trustedCertificates,
    int backlogBytes,
    Duration timeout,
    long maxOutputBytes) {}
