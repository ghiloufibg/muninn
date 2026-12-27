package io.github.ghiloufibg.muninn.store;

import java.util.List;

final class Encodings {

  static final EncodingLimits COMPACT_ONLY =
      new EncodingLimits(Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MAX_VALUE);
  static final EncodingLimits FULL_ONLY = new EncodingLimits(0, 0, 0);

  /** Every data structure test runs against the compact form, the full form and a mix. */
  static final List<EncodingLimits> ALL =
      List.of(COMPACT_ONLY, FULL_ONLY, new EncodingLimits(16, 8, 16));

  private Encodings() {}
}
