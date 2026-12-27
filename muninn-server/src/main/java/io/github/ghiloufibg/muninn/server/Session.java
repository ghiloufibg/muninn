package io.github.ghiloufibg.muninn.server;

/** Per-client state, confined to the execution thread. */
final class Session {

  private final ReplyChannel replies;
  private boolean closing;
  private int database;

  Session(final ReplyChannel replies) {
    this.replies = replies;
  }

  ReplyChannel replies() {
    return replies;
  }

  int database() {
    return database;
  }

  void selectDatabase(final int index) {
    database = index;
  }

  /** Once closing, no further request of this client is executed. */
  boolean isClosing() {
    return closing;
  }

  void markClosing() {
    closing = true;
  }
}
