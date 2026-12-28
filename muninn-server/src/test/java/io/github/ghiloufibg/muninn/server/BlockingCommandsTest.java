package io.github.ghiloufibg.muninn.server;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.ghiloufibg.muninn.protocol.Resp;
import io.github.ghiloufibg.muninn.server.EngineHarness.Client;
import java.util.List;
import org.junit.jupiter.api.Test;

class BlockingCommandsTest {

  private final EngineHarness harness = new EngineHarness();
  private final Client pusher = harness.connect();
  private final Client first = harness.connect();
  private final Client second = harness.connect();

  @Test
  void a_new_entry_reaches_every_waiting_reader() {
    pusher.run("XADD s 1-1 a 1");
    first.run("XREAD BLOCK 0 STREAMS s $");
    second.run("XREAD BLOCK 0 STREAMS other s 0 $");
    assertThat(first.replies()).isEmpty();
    pusher.run("XADD s 2-1 a 2");
    for (final Client reader : List.of(first, second)) {
      assertThat(reader.replies()).singleElement().asString().contains("2-1").doesNotContain("1-1");
    }
  }

  @Test
  void waiting_consumers_share_new_entries_and_the_log_repeats_who_got_what() {
    pusher.run("XGROUP CREATE s g $ MKSTREAM");
    first.run("XREADGROUP GROUP g one COUNT 1 BLOCK 0 STREAMS s >");
    second.run("XREADGROUP GROUP g two COUNT 1 BLOCK 0 STREAMS s >");
    pusher.run("XADD s 1-1 a 1");
    assertThat(first.replies()).singleElement().asString().contains("1-1");
    assertThat(second.replies()).isEmpty();
    pusher.run("XADD s 2-1 a 2");
    assertThat(second.replies()).singleElement().asString().contains("2-1");
    assertThat(harness.log())
        .containsExactly(
            "0 XGROUP CREATE s g $ MKSTREAM",
            "0 XGROUP CREATECONSUMER s g one",
            "0 XGROUP CREATECONSUMER s g two",
            "0 XADD s 1-1 a 1",
            "0 XGROUPSTATE s g 1-1 1 one 1000 1000 1-1 1000 1",
            "0 XADD s 2-1 a 2",
            "0 XGROUPSTATE s g 2-1 2 two 1000 1000 2-1 1000 1");
  }

  @Test
  void destroying_a_group_releases_its_waiting_consumers() {
    pusher.run("XGROUP CREATE s g $ MKSTREAM");
    first.run("XREADGROUP GROUP g one BLOCK 0 STREAMS s >");
    pusher.run("XGROUP DESTROY s g");
    assertThat(first.replies()).singleElement().asString().contains("NOGROUP");
  }

  @Test
  void a_reader_and_a_list_client_can_wait_for_the_same_key() {
    first.run("BLPOP k 0");
    second.run("XREAD BLOCK 1000 STREAMS k $");
    pusher.run("XADD k 1-1 a 1");
    assertThat(first.replies()).isEmpty();
    assertThat(second.replies()).hasSize(1);
    pusher.run("DEL k");
    pusher.run("RPUSH k v");
    assertThat(first.replies()).containsExactly(popped("k", "v"));
    second.run("XREAD BLOCK 1000 STREAMS none $");
    harness.advanceMillis(1_001);
    assertThat(second.replies()).hasSize(2).last().isInstanceOf(Resp.NullReply.class);
  }

  @Test
  void a_waiting_move_happens_as_soon_as_its_source_is_filled() {
    first.run("BLMOVE a b LEFT RIGHT 0");
    second.run("BLPOP b 0");
    pusher.run("RPUSH a 1 2");
    assertThat(first.replies()).containsExactly(Resp.bulk("1"));
    assertThat(second.replies()).containsExactly(popped("b", "1"));
    assertThat(pusher.run("LLEN a")).isEqualTo(Resp.integer(1));
    assertThat(harness.log())
        .containsExactly("0 RPUSH a 1 2", "0 LMOVE a b LEFT RIGHT", "0 LPOP b");
  }

  @Test
  void a_waiting_move_fails_without_losing_the_element_if_its_destination_is_no_list() {
    first.run("BLMOVE a b LEFT RIGHT 0");
    pusher.run("SET b text");
    pusher.run("RPUSH a 1");
    assertThat(first.replies()).singleElement().asString().contains("WRONGTYPE");
    assertThat(pusher.run("LLEN a")).isEqualTo(Resp.integer(1));
  }

  @Test
  void a_waiting_move_times_out_with_a_null() {
    first.run("BLMOVE a b LEFT RIGHT 1");
    harness.advanceMillis(1_001);
    assertThat(first.replies()).singleElement().isInstanceOf(Resp.NullReply.class);
  }

  @Test
  void a_push_wakes_waiting_clients_in_the_order_they_arrived() {
    first.run("BLPOP list 0");
    second.run("BRPOP list 0");
    assertThat(pusher.run("RPUSH list a b c")).isEqualTo(Resp.integer(3));

    assertThat(first.replies()).containsExactly(popped("list", "a"));
    assertThat(second.replies()).containsExactly(popped("list", "c"));
    assertThat(harness.log()).containsExactly("0 RPUSH list a b c", "0 LPOP list", "0 RPOP list");
  }

  @Test
  void one_element_wakes_only_one_client() {
    first.run("BLPOP list 0");
    second.run("BLPOP list 0");
    pusher.run("RPUSH list a");
    assertThat(second.replies()).isEmpty();

    pusher.run("RPUSH list b");
    assertThat(second.replies()).containsExactly(popped("list", "b"));
  }

  @Test
  void any_of_several_keys_wakes_the_client_exactly_once() {
    first.run("BLPOP one two one 0");
    pusher.run("RPUSH two x");
    pusher.run("RPUSH one y");

    assertThat(first.replies()).containsExactly(popped("two", "x"));
    assertThat(pusher.run("LLEN one")).isEqualTo(Resp.integer(1));
  }

  @Test
  void a_timeout_answers_null_at_its_deadline_and_not_before() {
    first.run("BLPOP list 0.5");
    second.run("BLPOP list 0");
    harness.advanceMillis(499);
    assertThat(first.replies()).isEmpty();

    harness.advanceMillis(1);
    assertThat(first.replies()).containsExactly(Resp.NullReply.ARRAY);
    assertThat(harness.engine().nextDeadline()).isEmpty();
    pusher.run("RPUSH list a");
    assertThat(second.replies()).containsExactly(popped("list", "a"));
  }

  @Test
  void a_disconnected_client_never_consumes_an_element() {
    first.run("BLPOP list 0");
    second.run("BLPOP list 0");
    first.disconnect();
    pusher.run("RPUSH list a");

    assertThat(first.replies()).isEmpty();
    assertThat(second.replies()).containsExactly(popped("list", "a"));
  }

  @Test
  void requests_after_a_blocked_one_wait_their_turn() {
    first.run("BLPOP list 0");
    first.run("SET k v");
    first.run("BLPOP list 0");
    first.run("GET k");
    assertThat(pusher.run("EXISTS k")).isEqualTo(Resp.integer(0));

    pusher.run("RPUSH list a");
    assertThat(first.replies()).containsExactly(popped("list", "a"), Resp.OK);
    pusher.run("RPUSH list b");
    assertThat(first.replies()).endsWith(popped("list", "b"), Resp.bulk("v"));
  }

  @Test
  void a_released_client_can_wake_the_next_one() {
    first.run("BLPOP start 0");
    first.run("RPUSH relay x");
    second.run("BLPOP relay 0");
    pusher.run("RPUSH start go");

    assertThat(second.replies()).containsExactly(popped("relay", "x"));
  }

  @Test
  void a_transaction_never_blocks_and_wakes_others_only_when_complete() {
    pusher.run("MULTI");
    pusher.run("BLPOP list 0");
    assertThat(pusher.run("EXEC")).isEqualTo(Resp.array(Resp.NullReply.ARRAY));

    first.run("BLPOP list 0");
    pusher.run("MULTI");
    pusher.run("RPUSH list a");
    pusher.run("DEL list");
    pusher.run("EXEC");
    assertThat(first.replies()).isEmpty();

    pusher.run("MULTI");
    pusher.run("RPUSH list b");
    pusher.run("LPUSH list c");
    pusher.run("EXEC");
    assertThat(first.replies()).containsExactly(popped("list", "c"));
    assertThat(harness.log()).endsWith("0 EXEC", "0 LPOP list");
  }

  @Test
  void a_renamed_list_wakes_clients_but_another_type_does_not() {
    first.run("BLPOP list 0");
    pusher.run("SET list text");
    pusher.run("DEL list");
    assertThat(first.replies()).isEmpty();

    pusher.run("RPUSH other a");
    pusher.run("RENAME other list");
    assertThat(first.replies()).containsExactly(popped("list", "a"));
  }

  @Test
  void databases_are_kept_apart() {
    first.run("BLPOP list 0");
    pusher.run("SELECT 1");
    pusher.run("RPUSH list a");

    assertThat(first.replies()).isEmpty();
  }

  private static Resp popped(final String key, final String value) {
    return Resp.array(Resp.bulk(key), Resp.bulk(value));
  }
}
