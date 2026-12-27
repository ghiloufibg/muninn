package io.github.ghiloufibg.muninn.server;

import io.github.ghiloufibg.muninn.core.Bytes;
import java.util.List;

/**
 * Receives every change to the keyspace as a command that reproduces it exactly, whenever it is
 * replayed: times are absolute, and random or time-driven removals name the keys involved.
 */
interface MutationLog {

  void append(int database, List<Bytes> command);
}
