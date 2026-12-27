package io.github.ghiloufibg.muninn.server;

/** Per-client state, confined to the execution thread. */
final class Session {

  private final ReplyChannel replies;
  private boolean closing;

  Session(final ReplyChannel replies) {
    this.replies = replies;
  }

  ReplyChannel replies() {
    return replies;
  }

  /** Once closing, no further request of this client is executed. */
  boolean isClosing() {
    return closing;
  }

  void markClosing() {
    closing = true;
  }
}
