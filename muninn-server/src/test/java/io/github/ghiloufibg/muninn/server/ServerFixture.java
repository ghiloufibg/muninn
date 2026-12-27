package io.github.ghiloufibg.muninn.server;

import io.github.ghiloufibg.muninn.client.MuninnClient;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/** A server on a free port plus the clients opened against it, all closed together. */
final class ServerFixture implements AutoCloseable {

  private static final Duration TIMEOUT = Duration.ofSeconds(20);

  private final MuninnServer server;
  private final List<MuninnClient> clients = new ArrayList<>();

  private ServerFixture(final MuninnServer server) {
    this.server = server;
  }

  static ServerFixture start(final String... settings) {
    final List<String> all = new ArrayList<>(List.of("port", "0", "save", ""));
    all.addAll(List.of(settings));
    return new ServerFixture(MuninnServer.start(ServerConfig.of(all.toArray(String[]::new))));
  }

  MuninnServer server() {
    return server;
  }

  synchronized MuninnClient connect() {
    final MuninnClient client = MuninnClient.connect("127.0.0.1", server.port(), TIMEOUT);
    clients.add(client);
    return client;
  }

  @Override
  public void close() {
    clients.forEach(MuninnClient::close);
    server.close();
  }
}
