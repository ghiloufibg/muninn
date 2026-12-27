package io.github.ghiloufibg.muninn.server;

import io.github.ghiloufibg.muninn.core.exception.MuninnCommandException;
import java.io.IOException;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.util.Optional;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;

final class Tls {

  private Tls() {}

  /** Loads the server's certificate and key. Empty if none is configured. */
  static Optional<SSLContext> load(final ServerConfig config) {
    if (config.tlsKeystore().isEmpty()) {
      return Optional.empty();
    }
    final Path file = config.tlsKeystore().get();
    final char[] password = config.tlsKeystorePassword().toCharArray();
    try {
      final KeyStore keystore = KeyStore.getInstance(file.toFile(), password);
      final KeyManagerFactory keys =
          KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
      keys.init(keystore, password);
      final SSLContext context = SSLContext.getInstance("TLS");
      context.init(keys.getKeyManagers(), null, null);
      return Optional.of(context);
    } catch (final IOException | GeneralSecurityException | IllegalArgumentException failure) {
      throw new MuninnCommandException(
          "could not load 'tls-keystore' " + file + ": " + failure.getMessage());
    }
  }
}
