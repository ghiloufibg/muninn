package io.github.ghiloufibg.muninn.server;

import io.github.ghiloufibg.muninn.protocol.ProtocolVersion;
import io.github.ghiloufibg.muninn.protocol.Resp;

/** Where the execution thread hands over a client's replies. Implementations must never block. */
interface ReplyChannel {

  /** Sends the final reply to one request. */
  void reply(Resp reply);

  /** Sends a message that is not the final reply to a request, such as a published one. */
  void push(Resp message);

  /** Applies to everything sent from here on. */
  void useProtocol(ProtocolVersion version);

  /** Closes the connection once everything sent before has been written. */
  void closeAfterReplies();
}
