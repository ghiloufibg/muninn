package io.github.ghiloufibg.muninn.client;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.core.exception.MuninnProtocolException;
import io.github.ghiloufibg.muninn.protocol.Resp;
import io.github.ghiloufibg.muninn.protocol.RespDecoder;
import io.github.ghiloufibg.muninn.protocol.RespEncoder;
import io.github.ghiloufibg.muninn.protocol.RespLimits;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;

/** Minimal blocking client. Not thread-safe. */
public final class MuninnClient implements AutoCloseable {

  private static final int READ_BUFFER = 16 * 1024;

  private final Socket socket;
  private final RespEncoder encoder = new RespEncoder();
  private final RespDecoder decoder = new RespDecoder(RespLimits.DEFAULT);
  private final byte[] readBuffer = new byte[READ_BUFFER];

  private MuninnClient(final Socket socket) {
    this.socket = socket;
  }

  public static MuninnClient connect(final String host, final int port, final Duration timeout) {
    final Socket socket = new Socket();
    try {
      socket.setTcpNoDelay(true);
      socket.setSoTimeout((int) timeout.toMillis());
      socket.connect(new InetSocketAddress(host, port), (int) timeout.toMillis());
      return new MuninnClient(socket);
    } catch (final IOException failure) {
      closeQuietly(socket);
      throw new UncheckedIOException(failure);
    }
  }

  /** Connects over TLS, and refuses servers whose certificate is not valid for the host. */
  public static MuninnClient connectSecurely(
      final String host, final int port, final Duration timeout, final SSLContext context) {
    final MuninnClient plain = connect(host, port, timeout);
    try {
      final SSLSocket encrypted =
          (SSLSocket) context.getSocketFactory().createSocket(plain.socket, host, port, true);
      final SSLParameters parameters = encrypted.getSSLParameters();
      parameters.setEndpointIdentificationAlgorithm("HTTPS");
      encrypted.setSSLParameters(parameters);
      encrypted.startHandshake();
      return new MuninnClient(encrypted);
    } catch (final IOException failure) {
      plain.close();
      throw new UncheckedIOException(failure);
    }
  }

  public Resp call(final String... arguments) {
    send(arguments);
    return read();
  }

  public Resp call(final List<Bytes> arguments) {
    send(arguments);
    return read();
  }

  public void send(final String... arguments) {
    send(Stream.of(arguments).map(Bytes::of).toList());
  }

  /** Sends without waiting for the reply, which allows pipelining. */
  public void send(final List<Bytes> arguments) {
    encoder.encodeRequest(arguments);
    try {
      encoder.drainTo(socket.getOutputStream());
    } catch (final IOException failure) {
      throw new UncheckedIOException(failure);
    }
  }

  public void sendRaw(final byte[] bytes) {
    try {
      socket.getOutputStream().write(bytes);
    } catch (final IOException failure) {
      throw new UncheckedIOException(failure);
    }
  }

  public Resp read() {
    try {
      while (true) {
        final Optional<Resp> value = decoder.next();
        if (value.isPresent()) {
          return value.get();
        }
        final int count = socket.getInputStream().read(readBuffer);
        if (count < 0) {
          throw new MuninnProtocolException("connection closed by the server");
        }
        decoder.feed(readBuffer, 0, count);
      }
    } catch (final IOException failure) {
      throw new UncheckedIOException(failure);
    }
  }

  @Override
  public void close() {
    closeQuietly(socket);
  }

  private static void closeQuietly(final Socket socket) {
    try {
      socket.close();
    } catch (final IOException _) {
      // Nothing useful can be done about a socket that fails to close.
    }
  }
}
