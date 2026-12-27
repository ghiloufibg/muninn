package io.github.ghiloufibg.muninn.server;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.core.TlsClient;
import io.github.ghiloufibg.muninn.core.exception.MuninnProtocolException;
import io.github.ghiloufibg.muninn.protocol.RespEncoder;
import io.github.ghiloufibg.muninn.protocol.command.ReplicationCommand.Address;
import java.io.BufferedInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.time.Duration;
import java.util.stream.Stream;

/** An authenticated connection from this server to another one. */
final class ServerConnection implements AutoCloseable {

  private static final int READ_BUFFER = 64 * 1024;
  private static final int MAX_LINE = 1024;

  private final Socket socket = new Socket();
  private InputStream input;
  private OutputStream output;

  /** Blocks. Closing the connection from another thread ends that early. */
  void open(
      final Address address,
      final ReplicationConfig config,
      final Duration connectTimeout,
      final Duration readTimeout)
      throws IOException {
    socket.connect(
        new InetSocketAddress(address.host(), address.port()), (int) connectTimeout.toMillis());
    socket.setTcpNoDelay(true);
    socket.setSoTimeout((int) readTimeout.toMillis());
    final Socket secured =
        config.encrypted()
            ? TlsClient.encrypt(
                socket,
                address.host(),
                address.port(),
                TlsClient.trusting(config.trustedCertificates()))
            : socket;
    input = new BufferedInputStream(secured.getInputStream(), READ_BUFFER);
    output = secured.getOutputStream();
    if (!config.password().isEmpty()) {
      send("AUTH", config.password());
      readStatus();
    }
  }

  InputStream input() {
    return input;
  }

  synchronized void send(final String... command) throws IOException {
    final RespEncoder encoder = new RespEncoder();
    encoder.encodeRequest(Stream.of(command).map(Bytes::of).toList());
    encoder.drainTo(output);
  }

  String readStatus() throws IOException {
    final StringBuilder line = new StringBuilder();
    int next = input.read();
    while (next != '\n') {
      if (next < 0) {
        throw new EOFException("the other server closed the connection");
      }
      if (line.length() == MAX_LINE) {
        throw new MuninnProtocolException("the other server does not speak Muninn's protocol");
      }
      line.append((char) next);
      next = input.read();
    }
    final String text = line.toString().strip();
    if (!text.startsWith("+")) {
      throw new MuninnProtocolException("the other server answered: " + text);
    }
    return text.substring(1);
  }

  @Override
  public void close() throws IOException {
    socket.close();
  }
}
