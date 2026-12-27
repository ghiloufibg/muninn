package io.github.ghiloufibg.muninn.store;

public enum ValueType {
  STRING("string"),
  LIST("list"),
  HASH("hash"),
  SET("set"),
  SORTED_SET("zset"),
  STREAM("stream");

  private final String displayName;

  ValueType(final String displayName) {
    this.displayName = displayName;
  }

  public String displayName() {
    return displayName;
  }
}
