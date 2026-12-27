package io.github.ghiloufibg.muninn.server;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.core.exception.MuninnCommandException;
import java.util.List;
import java.util.Map;

/** Stands in when the append-only file is turned off. */
final class DisabledMutationLog implements MutationLog {

  @Override
  public void append(final int database, final List<Bytes> command) {}

  @Override
  public void flush() {}

  @Override
  public void tick() {}

  @Override
  public boolean isWritable() {
    return true;
  }

  @Override
  public void rewrite() {
    throw new MuninnCommandException("the append-only file is disabled");
  }

  @Override
  public void startOver() {}

  @Override
  public Map<String, Object> describe() {
    return Map.of("aof_enabled", 0);
  }

  @Override
  public void close() {}
}
