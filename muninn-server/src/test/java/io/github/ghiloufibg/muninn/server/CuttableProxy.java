package io.github.ghiloufibg.muninn.server;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** Forwards connections to a server, and breaks them on request, like a bad network. */
final class CuttableProxy implements AutoCloseable {

  private final ServerSocket listener;
  private final int target;
  private final Set<Socket> sockets = ConcurrentHashMap.newKeySet();
  private volatile boolean refusing;

  CuttableProxy(final int target) throws IOException {
    this.target = target;
    this.listener = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
    Thread.ofVirtual().start(this::accept);
  }

  int port() {
    return listener.getLocalPort();
  }

  void cut() {
    sockets.forEach(CuttableProxy::close);
    sockets.clear();
  }

  void refuse(final boolean refuse) {
    refusing = refuse;
    if (refuse) {
      cut();
    }
  }

  @Override
  public void close() throws IOException {
    listener.close();
    cut();
  }

  private void accept() {
    while (!listener.isClosed()) {
      try {
        final Socket client = listener.accept();
        if (refusing) {
          client.close();
          continue;
        }
        final Socket server = new Socket(InetAddress.getLoopbackAddress(), target);
        sockets.add(client);
        sockets.add(server);
        Thread.ofVirtual().start(() -> forward(client, server));
        Thread.ofVirtual().start(() -> forward(server, client));
      } catch (final IOException _) {
        // The listener was closed, or the server is gone.
      }
    }
  }

  private static void forward(final Socket from, final Socket to) {
    try (from;
        to) {
      from.getInputStream().transferTo(to.getOutputStream());
    } catch (final IOException _) {
      // Cut.
    }
  }

  private static void close(final Socket socket) {
    try {
      socket.close();
    } catch (final IOException _) {
      // Already closed.
    }
  }
}
