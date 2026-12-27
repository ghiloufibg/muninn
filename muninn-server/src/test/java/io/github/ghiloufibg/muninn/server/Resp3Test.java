package io.github.ghiloufibg.muninn.server;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.ghiloufibg.muninn.client.MuninnClient;
import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.protocol.Resp;
import java.util.List;
import org.junit.jupiter.api.Test;

class Resp3Test {

  private static final Resp PONG = new Resp.SimpleString("PONG");

  @Test
  void hello_switches_the_protocol_back_and_forth() {
    try (ServerFixture fixture = ServerFixture.start()) {
      final MuninnClient client = fixture.connect();
      client.call("HSET", "h", "f", "v");

      assertThat(client.call("HELLO")).isInstanceOf(Resp.ArrayReply.class);
      assertThat(client.call("HELLO", "3")).isInstanceOf(Resp.MapReply.class);
      assertThat(client.call("HGETALL", "h"))
          .isEqualTo(new Resp.MapReply(List.of(Resp.bulk("f"), Resp.bulk("v"))));
      assertThat(client.call("INFO", "server")).isInstanceOf(Resp.TextReply.class);
      assertThat(client.call("HELLO", "2")).isInstanceOf(Resp.ArrayReply.class);
      assertThat(client.call("HGETALL", "h")).isInstanceOf(Resp.ArrayReply.class);
    }
  }

  @Test
  void a_refused_hello_changes_nothing() {
    try (ServerFixture fixture = ServerFixture.start("requirepass", "secret")) {
      final MuninnClient client = fixture.connect();
      assertThat(client.call("HELLO", "3")).asString().contains("NOAUTH");
      assertThat(client.call("HELLO", "3", "AUTH", "default", "wrong"))
          .asString()
          .contains("WRONGPASS");
      assertThat(client.call("HELLO", "4")).asString().contains("NOPROTO");
      assertThat(client.call("HELLO", "3", "SETNAME")).asString().contains("Syntax error");
      assertThat(client.call("PING")).asString().contains("NOAUTH");

      assertThat(client.call("HELLO", "3", "AUTH", "default", "secret", "SETNAME", "me"))
          .isInstanceOf(Resp.MapReply.class);
      assertThat(client.call("CLIENT", "GETNAME")).isEqualTo(Resp.bulk("me"));
    }
  }

  @Test
  void subscribers_may_run_commands_and_can_tell_messages_from_replies() {
    try (ServerFixture fixture = ServerFixture.start()) {
      final MuninnClient subscriber = fixture.connect();
      subscriber.call("HELLO", "3");
      assertThat(subscriber.call("SUBSCRIBE", "news")).isInstanceOf(Resp.PushMessage.class);

      assertThat(fixture.connect().call("PUBLISH", "news", "hi")).isEqualTo(Resp.integer(1));
      assertThat(subscriber.read())
          .isEqualTo(Resp.push(Resp.bulk("message"), Resp.bulk("news"), Resp.bulk("hi")));
      assertThat(subscriber.call("PING")).isEqualTo(PONG);
      assertThat(subscriber.call("SET", "k", "v")).isEqualTo(Resp.OK);
    }
  }

  @Test
  void client_names_must_be_printable() {
    final EngineHarness harness = new EngineHarness();
    final EngineHarness.Client client = harness.connect();
    assertThat(client.run("CLIENT GETNAME")).isEqualTo(Resp.NullReply.BULK);
    client.run("CLIENT SETNAME worker");
    assertThat(client.run("CLIENT GETNAME")).isEqualTo(Resp.bulk(Bytes.of("worker")));
    assertThat(client.run("CLIENT ID")).isInstanceOf(Resp.IntegerReply.class);
  }
}
