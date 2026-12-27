package io.github.ghiloufibg.muninn.protocol.command;

import io.github.ghiloufibg.muninn.core.Bytes;
import java.time.Duration;
import java.util.List;
import java.util.Optional;

/** A command that can wait until one of its keys has something for it. */
public interface MayBlock {

  List<Bytes> keys();

  /** Empty to wait forever. */
  Optional<Duration> timeout();

  /** Some commands wait only if asked to. */
  default boolean waits() {
    return true;
  }
}
