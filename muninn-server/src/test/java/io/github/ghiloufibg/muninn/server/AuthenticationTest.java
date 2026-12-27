package io.github.ghiloufibg.muninn.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.ghiloufibg.muninn.client.MuninnClient;
import io.github.ghiloufibg.muninn.core.exception.MuninnProtocolException;
import io.github.ghiloufibg.muninn.protocol.Resp;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class AuthenticationTest {

  private static final Resp REFUSED = Resp.error("NOAUTH", "Authentication required.");

  private final ServerFixture fixture = ServerFixture.start("requirepass", "secret");
  private final MuninnClient client = fixture.connect();

  @AfterEach
  void closeServer() {
    fixture.close();
  }

  @Test
  void nothing_works_before_logging_in() {
    for (final List<String> command :
        List.of(
            List.of("PING"),
            List.of("SET", "k", "v"),
            List.of("MULTI"),
            List.of("SUBSCRIBE", "c"),
            List.of("BLPOP", "l", "0"),
            List.of("CONFIG", "GET", "requirepass"),
            List.of("SHUTDOWN"))) {
      assertThat(client.call(command.toArray(String[]::new))).as("%s", command).isEqualTo(REFUSED);
    }
    assertThat(client.call("AUTH", "secret")).isEqualTo(Resp.OK);
    assertThat(client.call("DBSIZE")).isEqualTo(Resp.integer(0));
  }

  @Test
  void only_the_right_password_is_accepted() {
    assertThat(client.call("AUTH", "wrong")).asString().contains("WRONGPASS");
    assertThat(client.call("AUTH", "")).asString().contains("WRONGPASS");
    assertThat(client.call("AUTH", "someone", "secret")).asString().contains("WRONGPASS");
    assertThat(client.call("PING")).isEqualTo(REFUSED);
    assertThat(client.call("AUTH", "default", "secret")).isEqualTo(Resp.OK);
    assertThat(client.call("AUTH", "wrong")).asString().contains("WRONGPASS");
    assertThat(client.call("PING")).isEqualTo(new Resp.SimpleString("PONG"));
  }

  @Test
  void strangers_cannot_make_the_server_buffer_large_requests() {
    client.sendRaw(
        "*3\r\n$3\r\nSET\r\n$1\r\nk\r\n$100000000\r\n".getBytes(StandardCharsets.US_ASCII));

    assertThat(client.read()).asString().contains("Protocol error");
    assertThatThrownBy(client::read).isInstanceOf(MuninnProtocolException.class);
  }

  @Test
  void a_large_request_may_follow_the_login_without_waiting() {
    client.send("AUTH", "secret");
    client.send("SET", "k", "x".repeat(1_000_000));

    assertThat(client.read()).isEqualTo(Resp.OK);
    assertThat(client.read()).isEqualTo(Resp.OK);
  }

  @Test
  void a_changed_password_applies_to_new_clients_only() {
    client.call("AUTH", "secret");
    assertThat(client.call("CONFIG", "SET", "requirepass", "other")).isEqualTo(Resp.OK);
    assertThat(client.call("PING")).isEqualTo(new Resp.SimpleString("PONG"));

    final MuninnClient newcomer = fixture.connect();
    assertThat(newcomer.call("AUTH", "secret")).asString().contains("WRONGPASS");
    assertThat(newcomer.call("AUTH", "other")).isEqualTo(Resp.OK);

    client.call("CONFIG", "SET", "requirepass", "");
    assertThat(fixture.connect().call("PING")).isEqualTo(new Resp.SimpleString("PONG"));
    assertThat(client.call("AUTH", "secret")).asString().contains("without any password");
  }
}
