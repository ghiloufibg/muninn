package io.github.ghiloufibg.muninn.core;

import io.github.ghiloufibg.muninn.core.exception.MuninnCommandException;
import java.io.IOException;
import java.io.InputStream;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.util.Optional;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;

/** The connecting side of TLS. */
public final class TlsClient {

  private TlsClient() {}

  /** Trusts the certificates in a PEM file only, or else those the JVM trusts. */
  public static SSLContext trusting(final Optional<Path> certificates) {
    try {
      if (certificates.isEmpty()) {
        return SSLContext.getDefault();
      }
      final KeyStore trusted = KeyStore.getInstance(KeyStore.getDefaultType());
      trusted.load(null, null);
      try (InputStream input = Files.newInputStream(certificates.get())) {
        for (final Certificate certificate :
            CertificateFactory.getInstance("X.509").generateCertificates(input)) {
          trusted.setCertificateEntry("trusted-" + trusted.size(), certificate);
        }
      }
      final TrustManagerFactory managers =
          TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
      managers.init(trusted);
      final SSLContext context = SSLContext.getInstance("TLS");
      context.init(null, managers.getTrustManagers(), null);
      return context;
    } catch (final IOException | GeneralSecurityException failure) {
      throw new MuninnCommandException("could not load certificates: " + failure.getMessage());
    }
  }

  /** Encrypts a connection, and refuses servers whose certificate is not valid for the host. */
  public static SSLSocket encrypt(
      final Socket plain, final String host, final int port, final SSLContext context)
      throws IOException {
    final SSLSocket encrypted =
        (SSLSocket) context.getSocketFactory().createSocket(plain, host, port, true);
    final SSLParameters parameters = encrypted.getSSLParameters();
    parameters.setEndpointIdentificationAlgorithm("HTTPS");
    encrypted.setSSLParameters(parameters);
    encrypted.startHandshake();
    return encrypted;
  }
}
