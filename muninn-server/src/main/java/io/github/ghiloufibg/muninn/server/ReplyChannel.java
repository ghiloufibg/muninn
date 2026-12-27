package io.github.ghiloufibg.muninn.server;

import io.github.ghiloufibg.muninn.protocol.Resp;

/** Where the execution thread hands over a client's replies. Implementations must never block. */
interface ReplyChannel {

  /** Sends the final reply to one request. */
  void reply(Resp reply);

  /** Closes the connection once everything sent before has been written. */
  void closeAfterReplies();
}
