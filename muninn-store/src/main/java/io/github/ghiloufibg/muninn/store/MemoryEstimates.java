package io.github.ghiloufibg.muninn.store;

import io.github.ghiloufibg.muninn.core.Bytes;

/** Approximate heap costs on a 64-bit JVM with compressed references. */
final class MemoryEstimates {

  static final int ARRAY_HEADER = 16;
  static final int OBJECT = 24;
  static final int DICT_NODE = 32;
  static final int BYTES_OVERHEAD = OBJECT + ARRAY_HEADER;

  private MemoryEstimates() {}

  static long of(final Bytes bytes) {
    return BYTES_OVERHEAD + bytes.length();
  }
}
