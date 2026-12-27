package io.github.ghiloufibg.muninn.store;

public sealed interface RedisValue permits RString, RList, RHash, RSet, RSortedSet {

  ValueType type();

  Encoding encoding();

  /** Estimated heap footprint, maintained incrementally so that reading it is O(1). */
  long sizeInBytes();

  /** Empty collections do not exist in the keyspace. */
  boolean isEmpty();
}
