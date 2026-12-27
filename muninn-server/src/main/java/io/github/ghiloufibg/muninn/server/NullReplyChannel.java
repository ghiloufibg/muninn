package io.github.ghiloufibg.muninn.server;

import io.github.ghiloufibg.muninn.persistence.ChunkedBuffer;
import io.github.ghiloufibg.muninn.protocol.ProtocolVersion;
import io.github.ghiloufibg.muninn.protocol.Resp;

/** Discards replies, for sessions without a client behind them. */
enum NullReplyChannel implements ReplyChannel {
  INSTANCE;

  @Override
  public void reply(final Resp reply) {}

  @Override
  public void push(final Resp message) {}

  @Override
  public void useProtocol(final ProtocolVersion version) {}

  @Override
  public void skipReply() {}

  @Override
  public void stream(final byte[] commands) {}

  @Override
  public void sendSnapshot(final ChunkedBuffer snapshot) {}

  @Override
  public void closeNow() {}

  @Override
  public void closeAfterReplies() {}
}
