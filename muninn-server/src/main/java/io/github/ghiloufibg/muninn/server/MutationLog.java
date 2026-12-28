package io.github.ghiloufibg.muninn.server;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.persistence.ReplicationPosition;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * Receives every change to the keyspace as a command that reproduces it exactly, whenever it is
 * replayed: times are absolute, and random or time-driven removals name the keys involved.
 */
interface MutationLog extends AutoCloseable {

  void append(int database, List<Bytes> command);

  /** Lets the log note which part of a primary's history its content amounts to. */
  void recordPositionsFrom(Supplier<Optional<ReplicationPosition>> position);

  /**
   * Runs before the replies of a batch are sent. Throws only if those replies must not be sent,
   * because they would acknowledge changes that are not durable.
   */
  void flush();

  void tick();

  /** False while commands cannot be written, in which case further changes must be refused. */
  boolean isWritable();

  /** Starts compacting the log in the background. */
  void rewrite();

  /** Replaces the whole log after the keyspace was given entirely different content. */
  void startOver();

  Map<String, Object> describe();

  @Override
  void close();
}
