package io.github.ghiloufibg.muninn.server;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.time.Duration;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;

/** A client's socket, encrypted or not. */
final class Transport implements AutoCloseable {

  private static final Duration HANDSHAKE_TIMEOUT = Duration.ofSeconds(10);

  private final Socket plain;
  private final Socket effective;

  private Transport(final Socket plain, final Socket effective) {
    this.plain = plain;
    this.effective = effective;
  }

  static Transport plain(final Socket socket) {
    return new Transport(socket, socket);
  }

  static Transport encrypted(final Socket socket, final SSLContext context) throws IOException {
    final SSLSocket encrypted =
        (SSLSocket) context.getSocketFactory().createSocket(socket, null, socket.getPort(), true);
    encrypted.setUseClientMode(false);
    return new Transport(socket, encrypted);
  }

  /** Blocks until the client has completed the handshake, if there is one. */
  void prepare() throws IOException {
    if (effective instanceof SSLSocket encrypted) {
      plain.setSoTimeout((int) HANDSHAKE_TIMEOUT.toMillis());
      encrypted.startHandshake();
      plain.setSoTimeout(0);
    }
  }

  InputStream input() throws IOException {
    return effective.getInputStream();
  }

  OutputStream output() throws IOException {
    return effective.getOutputStream();
  }

  @Override
  public void close() throws IOException {
    effective.close();
  }

  /**
   * Closes without saying goodbye. A regular close of an encrypted socket waits for a pending
   * write, which never ends if the client has stopped reading.
   */
  void abort() throws IOException {
    plain.close();
  }
}
