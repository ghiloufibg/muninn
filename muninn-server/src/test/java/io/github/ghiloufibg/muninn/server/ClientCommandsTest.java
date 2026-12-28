package io.github.ghiloufibg.muninn.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.ghiloufibg.muninn.client.MuninnClient;
import io.github.ghiloufibg.muninn.protocol.Resp;
import org.junit.jupiter.api.Test;

class ClientCommandsTest {

  private final EngineHarness harness = new EngineHarness();
  private final EngineHarness.Client client = harness.connect();
  private final EngineHarness.Client other = harness.connect();

  private static long id(final EngineHarness.Client client) {
    return ((Resp.IntegerReply) client.run("CLIENT ID")).value();
  }

  private static String text(final Resp reply) {
    return ((Resp.TextReply) reply).value().toString();
  }

  @Test
  void clients_are_described_with_what_they_are_doing() {
    final long id = id(other);
    other.run("CLIENT SETNAME worker");
    other.run("CLIENT SETINFO LIB-NAME driver");
    other.run("CLIENT SETINFO LIB-VER 2.1");
    other.run("SELECT 1");
    other.run("CLIENT NO-TOUCH ON");
    other.run("CLIENT NO-EVICT ON");
    other.run("WATCH a b");
    other.run("MULTI");
    other.run("SET a 1");
    harness.advanceMillis(5_000);
    client.run("PING");

    assertThat(text(client.run("CLIENT LIST ID " + id)))
        .contains(" name=worker age=5 idle=5 flags=xeT db=1 ", " multi=1 watch=2 cmd=set ")
        .doesNotContain("cmd=client")
        .contains(" lib-name=driver lib-ver=2.1\n");
    assertThat(text(client.run("CLIENT INFO"))).contains(" flags=N db=0 ", " multi=-1 ");
    assertThat(text(client.run("CLIENT LIST")).lines()).hasSize(2);
  }

  @Test
  void clients_can_be_listed_by_type() {
    other.run("SUBSCRIBE news");
    assertThat(text(client.run("CLIENT LIST TYPE pubsub")).lines())
        .singleElement()
        .asString()
        .contains(" flags=P ", " sub=1 psub=0 ");
    assertThat(text(client.run("CLIENT LIST TYPE normal")).lines()).hasSize(1);
    assertThat(text(client.run("CLIENT LIST TYPE replica"))).isEmpty();
  }

  @Test
  void a_blocked_client_is_marked_and_can_be_unblocked() {
    final long id = id(other);
    other.run("BLPOP list 0");
    assertThat(text(client.run("CLIENT LIST"))).contains(" flags=b ");
    assertThat(client.run("CLIENT UNBLOCK " + id)).isEqualTo(Resp.integer(1));
    assertThat(other.replies().getLast()).isEqualTo(Resp.NullReply.ARRAY);

    other.run("BLPOP list 0");
    other.run("PING");
    assertThat(client.run("CLIENT UNBLOCK " + id + " ERROR")).isEqualTo(Resp.integer(1));
    assertThat(other.replies().reversed().get(1))
        .isEqualTo(Resp.error("UNBLOCKED", "client unblocked via CLIENT UNBLOCK"));
    assertThat(other.replies().getLast()).isEqualTo(new Resp.SimpleString("PONG"));

    other.run("WAIT 1 0");
    assertThat(client.run("CLIENT UNBLOCK " + id)).isEqualTo(Resp.integer(1));
    assertThat(other.replies().getLast()).isEqualTo(Resp.integer(0));
    assertThat(client.run("CLIENT UNBLOCK " + id)).isEqualTo(Resp.integer(0));
  }

  @Test
  void clients_are_killed_by_address_or_by_filters() {
    final EngineHarness.Client subscriber = harness.connect();
    subscriber.run("SUBSCRIBE news");
    assertThat(client.run("CLIENT KILL TYPE pubsub")).isEqualTo(Resp.integer(1));
    assertThat(subscriber.isClosed()).isTrue();
    assertThat(client.run("PUBLISH news x")).isEqualTo(Resp.integer(0));

    assertThat(client.run("CLIENT KILL MAXAGE 10")).isEqualTo(Resp.integer(0));
    harness.advanceMillis(10_000);
    assertThat(client.run("CLIENT KILL MAXAGE 10")).isEqualTo(Resp.integer(1));
    assertThat(other.isClosed()).isTrue();
    assertThat(client.isClosed()).isFalse();

    final EngineHarness.Client last = harness.connect();
    assertThat(client.run("CLIENT KILL " + last.address())).isEqualTo(Resp.OK);
    assertThat(last.isClosed()).isTrue();
    assertThat(client.run("CLIENT KILL " + last.address())).isInstanceOf(Resp.ErrorReply.class);
  }

  @Test
  void a_client_that_kills_itself_still_gets_its_reply() {
    assertThat(client.run("CLIENT KILL ID " + id(client))).isEqualTo(Resp.integer(0));
    assertThat(client.run("CLIENT KILL ID " + id(client) + " SKIPME no"))
        .isEqualTo(Resp.integer(1));
    assertThat(client.isClosed()).isTrue();
    assertThat(client.run("SET a 1")).isEqualTo(Resp.integer(1));
    assertThat(other.run("EXISTS a")).isEqualTo(Resp.integer(0));
  }

  @Test
  void a_killed_client_no_longer_waits() {
    other.run("BLPOP list 0");
    client.run("CLIENT KILL ID " + id(client) + " SKIPME no TYPE pubsub");
    client.run("CLIENT KILL TYPE normal");
    client.run("RPUSH list 1");
    assertThat(client.run("LLEN list")).isEqualTo(Resp.integer(1));
  }

  @Test
  void pausing_writes_lets_reads_through() {
    client.run("SET a 1");
    assertThat(client.run("CLIENT PAUSE 1000 WRITE")).isEqualTo(Resp.OK);
    assertThat(client.run("GET a")).isEqualTo(Resp.bulk("1"));
    final int before = other.replies().size();
    other.run("SET a 2");
    other.run("GET a");
    client.run("MULTI");
    client.run("INCR a");
    // As in Redis, a write is held even if it would only be queued.
    assertThat(client.run("EXEC")).isEqualTo(Resp.OK);
    assertThat(other.replies()).hasSize(before);
    harness.advanceMillis(999);
    assertThat(other.replies()).hasSize(before);
    harness.advanceMillis(1);
    assertThat(other.replies().subList(before, before + 2))
        .containsExactly(Resp.OK, Resp.bulk("2"));
    assertThat(client.replies().getLast()).isEqualTo(Resp.array(Resp.integer(3)));
  }

  @Test
  void pausing_everything_holds_reads_until_unpaused() {
    client.run("CLIENT PAUSE 60000");
    final int before = other.replies().size();
    other.run("PING");
    client.run("PING");
    assertThat(other.replies()).hasSize(before);
    final EngineHarness.Client rescuer = harness.connect();
    assertThat(rescuer.run("CLIENT UNPAUSE")).isEqualTo(Resp.OK);
    assertThat(other.replies()).hasSize(before + 1);
    assertThat(client.replies().getLast()).isEqualTo(new Resp.SimpleString("PONG"));
  }

  @Test
  void a_second_pause_neither_shortens_nor_weakens_the_first() {
    client.run("CLIENT PAUSE 1000 WRITE");
    other.run("CLIENT PAUSE 10 WRITE");
    other.run("SET a 1");
    harness.advanceMillis(500);
    assertThat(other.replies()).hasSize(1);
    harness.advanceMillis(500);
    assertThat(other.replies()).hasSize(2);
  }

  @Test
  void a_client_that_leaves_during_a_pause_is_forgotten() {
    client.run("CLIENT PAUSE 1000 WRITE");
    other.run("SET a 1");
    other.disconnect();
    harness.advanceMillis(1000);
    assertThat(client.run("EXISTS a")).isEqualTo(Resp.integer(0));
  }

  @Test
  void keys_expire_unnoticed_during_a_pause() {
    client.run("SET a 1 PX 100");
    client.run("CLIENT PAUSE 1000 WRITE");
    harness.advanceMillis(200);
    assertThat(client.run("GET a")).isEqualTo(Resp.NullReply.BULK);
    harness.engine().tick();
    assertThat(harness.log()).noneMatch(line -> line.contains("DEL"));
    harness.advanceMillis(800);
    client.run("GET a");
    assertThat(harness.log().getLast()).isEqualTo("0 DEL a");
  }

  @Test
  void replies_can_be_turned_off() {
    client.run("CLIENT REPLY OFF");
    client.run("SET a 1");
    assertThat(client.replies()).isEmpty();
    assertThat(client.skipped()).isEqualTo(2);
    assertThat(client.run("CLIENT REPLY ON")).isEqualTo(Resp.OK);

    client.run("CLIENT REPLY SKIP");
    client.run("INCR a");
    assertThat(client.replies()).hasSize(1);
    assertThat(client.run("GET a")).isEqualTo(Resp.bulk("2"));
  }

  @Test
  void published_messages_arrive_while_replies_are_off() {
    client.run("HELLO 3");
    client.run("CLIENT REPLY OFF");
    assertThat(client.run("SUBSCRIBE news")).asString().contains("subscribe");
    other.run("PUBLISH news hi");
    assertThat(client.pushed()).last().asString().contains("message");
  }

  @Test
  void reading_unnoticed_does_not_protect_from_eviction() {
    client.run("CONFIG SET maxmemory-policy allkeys-lru");
    client.run("SET old 1");
    client.run("SET new 1");
    client.run("CLIENT NO-TOUCH ON");
    client.run("GET old");
    client.run("CONFIG SET maxmemory " + (harness.keyspace().usedBytes() - 1));
    client.run("PING");
    assertThat(client.run("EXISTS old")).isEqualTo(Resp.integer(0));
    assertThat(client.run("EXISTS new")).isEqualTo(Resp.integer(1));
  }

  @Test
  void memory_usage_follows_the_size_of_the_value() {
    client.run("SET small 1");
    client.run("SET large " + "x".repeat(10_000));
    final long small = ((Resp.IntegerReply) client.run("MEMORY USAGE small")).value();
    final long large = ((Resp.IntegerReply) client.run("MEMORY USAGE large SAMPLES 0")).value();
    assertThat(small).isBetween(20L, 300L);
    assertThat(large - small).isBetween(9_000L, 11_000L);
  }

  @Test
  void a_real_connection_has_an_address_and_can_be_cut() {
    try (ServerFixture fixture = ServerFixture.start()) {
      final MuninnClient killer = fixture.connect();
      final MuninnClient victim = fixture.connect();
      final String description = victim.call("CLIENT", "INFO").toString();
      assertThat(description).contains("laddr=127.0.0.1:" + fixture.server().port());
      final String address = description.replaceAll("(?s).* addr=(\\S+) .*", "$1");
      assertThat(killer.call("CLIENT", "KILL", "ADDR", address)).isEqualTo(Resp.integer(1));
      assertThatThrownBy(() -> victim.call("PING")).isInstanceOf(RuntimeException.class);
      assertThat(killer.call("PING")).isEqualTo(new Resp.SimpleString("PONG"));
      killer.call("CONFIG", "SET", "slowlog-log-slower-than", "0");
      assertThat(killer.call("SLOWLOG", "GET", "1").toString()).contains("127.0.0.1:");
    }
  }

  @Test
  void a_failed_bitfield_overflow_leaves_no_key_behind() {
    assertThat(client.run("BITFIELD bits OVERFLOW FAIL INCRBY u2 0 9"))
        .isEqualTo(Resp.array(Resp.NullReply.BULK));
    assertThat(client.run("EXISTS bits")).isEqualTo(Resp.integer(0));
    client.run("BITFIELD bits SET u8 0 1 GET u8 0");
    assertThat(harness.log()).containsExactly("0 BITFIELD bits SET u8 0 1 GET u8 0");
  }
}
