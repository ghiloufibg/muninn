package io.github.ghiloufibg.muninn.server;

import java.util.concurrent.CountDownLatch;

/** Runs a server in its own process, so that a test can kill it without warning. */
public final class CrashTestServer {

  private CrashTestServer() {}

  public static void main(final String[] settings) throws InterruptedException {
    final MuninnServer server = MuninnServer.start(ServerConfig.of(settings));
    System.out.println(server.port());
    new CountDownLatch(1).await();
  }
}
