package io.github.ghiloufibg.muninn.store;

public sealed interface RedisValue permits RString, RList, RHash, RSet, RSortedSet, RStream {

  ValueType type();

  Encoding encoding();

  /** Estimated memory footprint, maintained incrementally so that reading it is O(1). */
  long sizeInBytes();

  /** Empty collections do not exist in the keyspace. */
  boolean isEmpty();

  /** Called once the keyspace no longer holds this value, which must not be used afterwards. */
  default void release() {}
}
