package io.github.ghiloufibg.muninn.store;

/** What happens to keys whose expiry has passed. */
public enum ExpiryMode {
  REMOVE,
  /**
   * They seem to be gone, but wait to be removed explicitly. Such a keyspace must not be written.
   */
  HIDE,
  /**
   * They stay visible. Repeating recorded commands needs this: a command that ran before a key
   * expired must still find that key, although its expiry has passed since.
   */
  IGNORE
}
