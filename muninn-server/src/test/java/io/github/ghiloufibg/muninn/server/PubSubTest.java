package io.github.ghiloufibg.muninn.server;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.ghiloufibg.muninn.protocol.Resp;
import io.github.ghiloufibg.muninn.server.EngineHarness.Client;
import org.junit.jupiter.api.Test;

class PubSubTest {

  private final EngineHarness harness = new EngineHarness();
  private final Client publisher = harness.connect();
  private final Client subscriber = harness.connect();

  @Test
  void every_name_is_confirmed_but_only_the_last_completes_the_request() {
    subscriber.run("SUBSCRIBE a b");

    assertThat(subscriber.pushed()).containsExactly(event("subscribe", "a", 1));
    assertThat(subscriber.replies()).containsExactly(event("subscribe", "b", 2));
  }

  @Test
  void a_message_reaches_each_matching_subscription() {
    subscriber.run("SUBSCRIBE news");
    subscriber.run("PSUBSCRIBE n*");
    subscriber.run("PSUBSCRIBE x*");

    assertThat(publisher.run("PUBLISH news hi")).isEqualTo(Resp.integer(2));
    assertThat(subscriber.pushed())
        .containsExactly(
            Resp.array(Resp.bulk("message"), Resp.bulk("news"), Resp.bulk("hi")),
            Resp.array(Resp.bulk("pmessage"), Resp.bulk("n*"), Resp.bulk("news"), Resp.bulk("hi")));
  }

  @Test
  void unsubscribing_and_disconnecting_stop_delivery() {
    subscriber.run("SUBSCRIBE a b");
    subscriber.run("UNSUBSCRIBE a");
    assertThat(publisher.run("PUBLISH a x")).isEqualTo(Resp.integer(0));
    assertThat(publisher.run("PUBLISH b x")).isEqualTo(Resp.integer(1));

    subscriber.disconnect();
    assertThat(publisher.run("PUBLISH b x")).isEqualTo(Resp.integer(0));
  }

  @Test
  void subscribed_clients_are_limited_until_they_unsubscribe() {
    subscriber.run("SUBSCRIBE a");
    assertThat(subscriber.run("GET k")).asString().contains("Can't execute 'get'");
    subscriber.run("UNSUBSCRIBE");
    assertThat(subscriber.run("GET k")).isEqualTo(Resp.NullReply.BULK);
  }

  @Test
  void subscribing_inside_a_transaction_is_refused() {
    subscriber.run("MULTI");
    assertThat(subscriber.run("SUBSCRIBE a")).asString().contains("not allowed");
    assertThat(subscriber.run("EXEC")).asString().contains("EXECABORT");
  }

  private static Resp event(final String name, final String channel, final int count) {
    return Resp.array(Resp.bulk(name), Resp.bulk(channel), Resp.integer(count));
  }
}
