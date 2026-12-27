package io.github.ghiloufibg.muninn.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.ghiloufibg.muninn.client.MuninnClient;
import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.core.exception.MuninnCommandException;
import io.github.ghiloufibg.muninn.core.exception.MuninnProtocolException;
import io.github.ghiloufibg.muninn.protocol.Resp;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class ServerTest {

  private final ServerFixture fixture = ServerFixture.start("proto-max-bulk-len", "1000000");
  private final MuninnClient client = fixture.connect();

  @AfterEach
  void closeServer() {
    fixture.close();
  }

  @Test
  void first_command_set_works() {
    assertThat(client.call("PING")).isEqualTo(new Resp.SimpleString("PONG"));
    assertThat(client.call("PING", "hi")).isEqualTo(Resp.bulk("hi"));
    assertThat(client.call("ECHO", "raven")).isEqualTo(Resp.bulk("raven"));
    assertThat(client.call("SET", "k", "v")).isEqualTo(Resp.OK);
    assertThat(client.call("GET", "k")).isEqualTo(Resp.bulk("v"));
    assertThat(client.call("GET", "missing")).isEqualTo(Resp.NullReply.BULK);
    assertThat(client.call("TYPE", "k")).isEqualTo(new Resp.SimpleString("string"));
    assertThat(client.call("TYPE", "missing")).isEqualTo(new Resp.SimpleString("none"));
    assertThat(client.call("EXISTS", "k", "k", "missing")).isEqualTo(Resp.integer(2));
    assertThat(client.call("KEYS", "k*")).isEqualTo(Resp.array(Resp.bulk("k")));
    assertThat(client.call("DEL", "k", "missing")).isEqualTo(Resp.integer(1));
    assertThat(client.call("KEYS", "*")).isEqualTo(Resp.array());
  }

  @Test
  void binary_keys_and_values_survive() {
    final Bytes key = Bytes.wrap(new byte[] {0, '\r', '\n', (byte) 0xff});
    final Bytes value = Bytes.wrap(new byte[100_000]);

    client.call(List.of(Bytes.of("SET"), key, value));

    assertThat(client.call(List.of(Bytes.of("GET"), key))).isEqualTo(Resp.bulk(value));
  }

  @Test
  void command_errors_keep_the_connection_open() {
    assertThat(client.call("NOPE")).isEqualTo(new Resp.ErrorReply("ERR unknown command 'NOPE'"));
    assertThat(client.call("GET"))
        .isEqualTo(new Resp.ErrorReply("ERR wrong number of arguments for 'get' command"));
    assertThat(client.call("PING")).isEqualTo(new Resp.SimpleString("PONG"));
  }

  @Test
  void pipelined_replies_come_back_in_order() {
    final int requests = 5_000;
    Thread.ofVirtual()
        .start(
            () -> {
              for (int i = 0; i < requests; i++) {
                if (i % 7 == 0) {
                  client.send("BAD" + i);
                } else {
                  client.send("ECHO", Integer.toString(i));
                }
              }
            });
    for (int i = 0; i < requests; i++) {
      final Resp expected =
          i % 7 == 0
              ? new Resp.ErrorReply("ERR unknown command 'BAD" + i + "'")
              : Resp.bulk(Integer.toString(i));
      assertThat(client.read()).isEqualTo(expected);
    }
  }

  @Test
  void a_request_split_across_packets_is_reassembled() throws InterruptedException {
    for (final byte next : "*2\r\n$4\r\nECHO\r\n$2\r\nhi\r\n".getBytes(StandardCharsets.UTF_8)) {
      client.sendRaw(new byte[] {next});
      Thread.sleep(1);
    }
    assertThat(client.read()).isEqualTo(Resp.bulk("hi"));
  }

  @Test
  void a_malformed_frame_closes_only_its_own_connection() {
    final MuninnClient broken = fixture.connect();
    broken.sendRaw("*1\r\n:1\r\n".getBytes(StandardCharsets.UTF_8));

    assertThat(broken.read())
        .isInstanceOf(Resp.ErrorReply.class)
        .asString()
        .contains("Protocol error");
    assertThatThrownBy(broken::read).isInstanceOf(MuninnProtocolException.class);
    assertThat(client.call("PING")).isEqualTo(new Resp.SimpleString("PONG"));
  }

  @Test
  void quit_replies_then_closes() {
    assertThat(client.call("QUIT")).isEqualTo(Resp.OK);
    assertThatThrownBy(client::read).isInstanceOf(MuninnProtocolException.class);
  }

  @Test
  void a_thousand_concurrent_clients_are_served() throws InterruptedException, ExecutionException {
    final int clientCount = 1_000;
    try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
      final List<MuninnClient> connected = new ArrayList<>();
      for (int i = 0; i < clientCount; i++) {
        connected.add(fixture.connect());
      }
      final List<Future<Resp>> replies = new ArrayList<>();
      for (int i = 0; i < clientCount; i++) {
        final String id = Integer.toString(i);
        final MuninnClient each = connected.get(i);
        replies.add(
            executor.submit(
                () -> {
                  each.call("SET", "key:" + id, id);
                  return each.call("GET", "key:" + id);
                }));
      }
      for (int i = 0; i < clientCount; i++) {
        assertThat(replies.get(i).get()).isEqualTo(Resp.bulk(Integer.toString(i)));
      }
    }
  }

  @Test
  void invalid_settings_are_rejected() {
    assertThatThrownBy(() -> ServerConfig.of("port", "99999"))
        .isInstanceOf(MuninnCommandException.class);
    assertThatThrownBy(() -> ServerConfig.of("prot", "1"))
        .isInstanceOf(MuninnCommandException.class);
  }
}
