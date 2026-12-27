package io.github.ghiloufibg.muninn.store;

import java.util.Locale;

public enum Encoding {
  INT,
  RAW,
  LISTPACK,
  QUICKLIST,
  INTSET,
  HASHTABLE,
  SKIPLIST,
  STREAM;

  public String displayName() {
    return name().toLowerCase(Locale.ROOT);
  }
}
