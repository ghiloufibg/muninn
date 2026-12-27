package io.github.ghiloufibg.muninn.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.ghiloufibg.muninn.client.MuninnClient;
import io.github.ghiloufibg.muninn.core.exception.MuninnCommandException;
import io.github.ghiloufibg.muninn.core.exception.MuninnProtocolException;
import io.github.ghiloufibg.muninn.protocol.Resp;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TlsTest {

  private static final String PASSWORD = "changeit";
  private static final Duration TIMEOUT = Duration.ofSeconds(20);

  @TempDir private static Path directory;
  private static Path keystore;
  private static SSLContext trusting;

  @BeforeAll
  static void createCertificate()
      throws IOException, InterruptedException, GeneralSecurityException {
    keystore = directory.resolve("server.p12");
    final int exitCode =
        new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
                "-genkeypair",
                "-alias",
                "muninn",
                "-keyalg",
                "EC",
                "-dname",
                "CN=localhost",
                "-ext",
                "san=ip:127.0.0.1",
                "-storetype",
                "PKCS12",
                "-storepass",
                PASSWORD,
                "-keystore",
                keystore.toString())
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start()
            .waitFor();
    assertThat(exitCode).isZero();

    final KeyStore trusted = KeyStore.getInstance(KeyStore.getDefaultType());
    trusted.load(null, null);
    trusted.setCertificateEntry(
        "muninn",
        KeyStore.getInstance(keystore.toFile(), PASSWORD.toCharArray()).getCertificate("muninn"));
    final TrustManagerFactory managers =
        TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
    managers.init(trusted);
    trusting = SSLContext.getInstance("TLS");
    trusting.init(null, managers.getTrustManagers(), null);
  }

  @Test
  void commands_of_any_size_work_over_an_encrypted_connection() {
    try (ServerFixture fixture = start();
        MuninnClient client = connect(fixture)) {
      final String large = "x".repeat(3_000_000);
      assertThat(client.call("SET", "large", large)).isEqualTo(Resp.OK);
      assertThat(client.call("GET", "large")).isEqualTo(Resp.bulk(large));
      for (int i = 0; i < 1_000; i++) {
        client.send("INCR", "n");
      }
      for (int i = 1; i <= 1_000; i++) {
        assertThat(client.read()).isEqualTo(Resp.integer(i));
      }
    }
  }

  @Test
  void a_client_that_does_not_encrypt_gets_nowhere() {
    try (ServerFixture fixture = start();
        MuninnClient encrypted = connect(fixture)) {
      final MuninnClient plain = fixture.connect();
      assertThatThrownBy(() -> plain.call("PING"))
          .isInstanceOfAny(MuninnProtocolException.class, UncheckedIOException.class);
      assertThat(encrypted.call("PING")).isEqualTo(new Resp.SimpleString("PONG"));
    }
  }

  @Test
  void a_client_refuses_a_certificate_it_does_not_trust() throws GeneralSecurityException {
    final SSLContext suspicious = SSLContext.getDefault();
    try (ServerFixture fixture = start()) {
      assertThatThrownBy(
              () ->
                  MuninnClient.connectSecurely(
                      "127.0.0.1", fixture.server().port(), TIMEOUT, suspicious))
          .isInstanceOf(UncheckedIOException.class);
    }
  }

  @Test
  void stuck_clients_hold_up_neither_publishers_nor_the_shutdown() {
    final ServerFixture fixture = start("pubsub-output-limit", "1mb");
    try (MuninnClient subscriber = connect(fixture);
        MuninnClient reader = connect(fixture);
        MuninnClient publisher = connect(fixture)) {
      subscriber.call("SUBSCRIBE", "news");
      final String payload = "x".repeat(100_000);
      int published = 0;
      while (!publisher.call("PUBLISH", "news", payload).equals(Resp.integer(0))) {
        assertThat(published++).isLessThan(1_000);
      }

      publisher.call("SET", "big", payload);
      for (int i = 0; i < 1_000; i++) {
        reader.send("GET", "big");
      }
      final long start = System.nanoTime();
      fixture.server().close();
      assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(5));
    }
  }

  @Test
  void a_bad_keystore_is_reported_at_startup_and_its_password_stays_hidden() {
    assertThatThrownBy(
            () ->
                ServerFixture.start(
                    "tls-keystore", keystore.toString(), "tls-keystore-password", "wrong"))
        .isInstanceOf(MuninnCommandException.class)
        .hasMessageContaining("tls-keystore");
    try (ServerFixture fixture = start();
        MuninnClient client = connect(fixture)) {
      assertThat(client.call("CONFIG", "GET", "*").toString()).doesNotContain(PASSWORD);
    }
  }

  @Test
  void replicas_can_encrypt_their_connection_to_the_primary()
      throws IOException, GeneralSecurityException {
    final Path pem = directory.resolve("ca.pem");
    final byte[] certificate =
        KeyStore.getInstance(keystore.toFile(), PASSWORD.toCharArray())
            .getCertificate("muninn")
            .getEncoded();
    Files.writeString(
        pem,
        "-----BEGIN CERTIFICATE-----\n"
            + Base64.getMimeEncoder().encodeToString(certificate)
            + "\n-----END CERTIFICATE-----\n");
    try (ServerFixture primary = start();
        MuninnClient writer = connect(primary);
        ServerFixture trusted = replicaOf(primary, "tls-ca-cert-file", pem.toString());
        ServerFixture suspicious = replicaOf(primary)) {
      writer.call("SET", "k", "x".repeat(1_000_000));
      final MuninnClient reader = trusted.connect();
      ReplicationTest.await(() -> reader.call("GET", "k").equals(writer.call("GET", "k")));
      assertThat(ReplicationTest.info(suspicious.connect(), "master_link_status"))
          .isEqualTo("down");
    }
  }

  private static ServerFixture replicaOf(final ServerFixture primary, final String... settings) {
    final List<String> all =
        new ArrayList<>(
            List.of("replicaof", "127.0.0.1 " + primary.server().port(), "tls-replication", "yes"));
    all.addAll(List.of(settings));
    return ServerFixture.start(all.toArray(String[]::new));
  }

  private static ServerFixture start(final String... settings) {
    final String[] all = Arrays.copyOf(settings, settings.length + 4);
    all[settings.length] = "tls-keystore";
    all[settings.length + 1] = keystore.toString();
    all[settings.length + 2] = "tls-keystore-password";
    all[settings.length + 3] = PASSWORD;
    return ServerFixture.start(all);
  }

  private static MuninnClient connect(final ServerFixture fixture) {
    return MuninnClient.connectSecurely("127.0.0.1", fixture.server().port(), TIMEOUT, trusting);
  }
}
