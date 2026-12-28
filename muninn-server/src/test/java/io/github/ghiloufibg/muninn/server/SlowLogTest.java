package io.github.ghiloufibg.muninn.server;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.ghiloufibg.muninn.protocol.Resp;
import java.util.List;
import org.junit.jupiter.api.Test;

class SlowLogTest {

  private final EngineHarness harness = new EngineHarness();
  private final EngineHarness.Client client = harness.connect();

  private List<Resp> entries(final String command) {
    return ((Resp.ArrayReply) client.run(command)).elements();
  }

  private static List<Resp> fields(final Resp entry) {
    return ((Resp.ArrayReply) entry).elements();
  }

  @Test
  void only_slow_commands_are_recorded() {
    client.run("SET a 1");
    assertThat(client.run("SLOWLOG LEN")).isEqualTo(Resp.integer(0));
    client.run("CLIENT SETNAME reporter");
    client.run("CONFIG SET slowlog-log-slower-than 1000");
    client.run("RPUSH list 1");
    harness.advanceClockWhenRead();
    client.run("SET a 1 PX 5");
    final List<Resp> recorded = entries("SLOWLOG GET");
    assertThat(recorded).isNotEmpty();
    final List<Resp> slowest = fields(recorded.getLast());
    assertThat(slowest).hasSize(6);
    assertThat(((Resp.IntegerReply) slowest.get(2)).value()).isGreaterThanOrEqualTo(1_000);
    assertThat(slowest.get(3))
        .isEqualTo(
            Resp.array(
                Resp.bulk("SET"), Resp.bulk("a"), Resp.bulk("1"), Resp.bulk("PX"), Resp.bulk("5")));
    assertThat(slowest.get(4).toString()).contains("127.0.0.1:");
    assertThat(slowest.get(5)).isEqualTo(Resp.bulk("reporter"));
  }

  @Test
  void a_threshold_of_zero_records_everything_and_a_negative_one_nothing() {
    client.run("CONFIG SET slowlog-log-slower-than 0");
    client.run("SET a 1");
    client.run("GET a");
    assertThat(entries("SLOWLOG GET 1")).hasSize(1);
    assertThat(entries("SLOWLOG GET -1")).hasSize(4);
    client.run("CONFIG SET slowlog-log-slower-than -1");
    client.run("SLOWLOG RESET");
    client.run("SET a 1");
    assertThat(client.run("SLOWLOG LEN")).isEqualTo(Resp.integer(0));
    assertThat(client.run("CONFIG SET slowlog-log-slower-than soon"))
        .asString()
        .contains("integer");
  }

  @Test
  void the_oldest_entries_make_room() {
    client.run("CONFIG SET slowlog-log-slower-than 0");
    client.run("CONFIG SET slowlog-max-len 2");
    client.run("SET a 1");
    client.run("SET b 1");
    client.run("SET c 1");
    assertThat(client.run("SLOWLOG LEN")).isEqualTo(Resp.integer(2));
    assertThat(client.run("SLOWLOG GET").toString()).contains("LEN", "=c]").doesNotContain("=b]");
    client.run("CONFIG SET slowlog-max-len 0");
    assertThat(client.run("SLOWLOG LEN")).isEqualTo(Resp.integer(0));
    assertThat(client.run("CONFIG SET slowlog-max-len -1")).isInstanceOf(Resp.ErrorReply.class);
  }

  @Test
  void long_commands_are_shortened_and_passwords_left_out() {
    client.run("CONFIG SET slowlog-log-slower-than 0");
    client.run("RPUSH list " + "x".repeat(200) + " y".repeat(40));
    final List<Resp> arguments =
        ((Resp.ArrayReply) fields(entries("SLOWLOG GET 1").getFirst()).get(3)).elements();
    assertThat(arguments).hasSize(32);
    assertThat(arguments.get(2)).isEqualTo(Resp.bulk("x".repeat(128) + "... (72 more bytes)"));
    assertThat(arguments.getLast()).isEqualTo(Resp.bulk("... (12 more arguments)"));

    client.run("CONFIG SET requirepass secret");
    assertThat(client.run("SLOWLOG GET 1").toString())
        .contains("requirepass", "(redacted)")
        .doesNotContain("secret");
  }

  @Test
  void commands_in_a_transaction_are_recorded_one_by_one() {
    client.run("CONFIG SET slowlog-log-slower-than 0");
    client.run("SLOWLOG RESET");
    client.run("MULTI");
    client.run("SET a 1");
    client.run("INCR a");
    client.run("EXEC");
    assertThat(client.run("SLOWLOG LEN")).isEqualTo(Resp.integer(3));
  }
}
