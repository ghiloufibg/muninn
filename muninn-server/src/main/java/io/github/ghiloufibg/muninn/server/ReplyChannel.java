package io.github.ghiloufibg.muninn.server;

import io.github.ghiloufibg.muninn.persistence.ChunkedBuffer;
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

  /** Tells that a request will not be answered. */
  void skipReply();

  /** Sends commands to a replica. */
  void stream(byte[] commands);

  /** Sends all data to a replica. */
  void sendSnapshot(ChunkedBuffer snapshot);

  /** Closes the connection once everything sent before has been written. */
  void closeAfterReplies();

  /** Closes the connection even if the client has stopped reading. */
  void closeNow();
}
