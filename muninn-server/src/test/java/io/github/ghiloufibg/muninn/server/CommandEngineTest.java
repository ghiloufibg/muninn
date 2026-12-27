package io.github.ghiloufibg.muninn.server;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.ghiloufibg.muninn.core.Bytes;
import io.github.ghiloufibg.muninn.persistence.SnapshotFile;
import io.github.ghiloufibg.muninn.protocol.Resp;
import io.github.ghiloufibg.muninn.protocol.command.CommandParser;
import io.github.ghiloufibg.muninn.store.EncodingLimits;
import io.github.ghiloufibg.muninn.store.Keyspace;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/** Drives the engine directly, with a fake clock and a recorded mutation log. */
class CommandEngineTest {

  private final CommandParser parser = new CommandParser();
  private final List<String> log = new ArrayList<>();
  private final List<Resp> replies = new ArrayList<>();
  private long now = 1_000;
  private boolean writable = true;
  private final Keyspace keyspace =
      new Keyspace(2, EncodingLimits.DEFAULT, () -> Instant.ofEpochMilli(now), new Random(1));
  private final CommandEngine engine =
      new CommandEngine(
          keyspace,
          ServerConfig.of(),
          new SnapshotManager(
              keyspace,
              new SnapshotFile(Path.of("unused")),
              SavePoints.parse(""),
              Runnable::run,
              Runnable::run),
          new RecordingLog());
  private final Session session = new Session(new RecordingChannel());

  @Test
  void only_commands_that_change_data_are_logged() {
    run("SET k v");
    run("GET k");
    run("DEL missing");
    run("SADD s a");
    run("SADD s a");
    run("SELECT 1");
    run("SET k v");
    run("INCR k");

    assertThat(log).containsExactly("0 SET k v", "0 SADD s a", "1 SET k v");
  }

  @Test
  void relative_expiries_are_logged_as_absolute_times() {
    run("SET k v EX 10");
    run("EXPIRE k 20");
    run("PEXPIRE k 5");

    assertThat(log)
        .containsExactly("0 SET k v PXAT 11000", "0 PEXPIREAT k 21000", "0 PEXPIREAT k 1005");
  }

  @Test
  void random_and_inexact_commands_are_logged_by_their_result() {
    run("SADD s only");
    run("SPOP s");
    run("INCRBYFLOAT f 1.5");

    assertThat(log).containsExactly("0 SADD s only", "0 SREM s only", "0 SET f 1.5 KEEPTTL");
  }

  @Test
  void lazy_expiry_is_logged_before_the_command_that_found_it() {
    run("SET k 5 PX 10");
    now += 10;
    run("INCR k");

    assertThat(log).containsExactly("0 SET k 5 PXAT 1010", "0 DEL k", "0 INCR k");
    assertThat(replies.getLast()).isEqualTo(Resp.integer(1));
  }

  @Test
  void the_active_cycle_logs_its_removals() {
    run("SET k v PX 10");
    now += 10;
    engine.tick();

    assertThat(log).endsWith("0 DEL k");
  }

  @Test
  void evictions_are_logged_before_the_write_that_needed_room() {
    run("SET old x");
    run("SET recent x");
    run("GET old");
    run("CONFIG SET maxmemory-policy allkeys-lru");
    run("CONFIG SET maxmemory 1");
    run("SET new x");

    assertThat(log)
        .containsExactly(
            "0 SET old x", "0 SET recent x", "0 DEL recent", "0 DEL old", "0 SET new x");
  }

  @Test
  void only_growing_commands_fail_when_memory_is_full() {
    run("SET k v");
    run("CONFIG SET maxmemory 1");

    run("SET k2 v");
    assertThat(replies.getLast())
        .isEqualTo(Resp.error("OOM", "command not allowed when used memory > 'maxmemory'."));
    run("GET k");
    assertThat(replies.getLast()).isEqualTo(Resp.bulk("v"));
    run("DEL k");
    assertThat(replies.getLast()).isEqualTo(Resp.integer(1));
    run("SET k2 v");
    assertThat(replies.getLast()).isEqualTo(Resp.OK);
  }

  @Test
  void changes_are_refused_while_the_log_cannot_be_written() {
    run("SET k v");
    writable = false;

    run("DEL k");
    assertThat(replies.getLast()).asString().contains("MISCONF");
    run("GET k");
    assertThat(replies.getLast()).isEqualTo(Resp.bulk("v"));
  }

  @Test
  void a_transaction_is_logged_as_one_unit_and_only_if_it_changes_data() {
    run("MULTI");
    run("GET k");
    run("EXEC");
    assertThat(log).isEmpty();

    run("MULTI");
    run("GET k");
    run("SET k 1");
    run("SELECT 1");
    run("INCR k");
    run("EXEC");
    assertThat(log).containsExactly("0 MULTI", "0 SET k 1", "1 INCR k", "1 EXEC");
  }

  @Test
  void a_watched_key_that_expires_aborts_the_transaction() {
    run("SET k v PX 10");
    run("WATCH k");
    now += 10;
    run("MULTI");
    run("SET other v");
    run("EXEC");

    assertThat(replies.getLast()).isEqualTo(Resp.NullReply.ARRAY);
    assertThat(keyspace.db(0).contains(Bytes.of("other"))).isFalse();
  }

  @Test
  void a_transaction_that_does_not_fit_in_memory_runs_nothing() {
    run("SET k v");
    run("CONFIG SET maxmemory 1");
    run("MULTI");
    run("DEL k");
    run("SET k2 v");
    run("EXEC");

    assertThat(replies.getLast()).asString().contains("OOM");
    assertThat(keyspace.db(0).contains(Bytes.of("k"))).isTrue();
  }

  @Test
  void saving_inside_a_transaction_is_refused() {
    run("MULTI");
    run("BGREWRITEAOF");
    assertThat(replies.getLast()).asString().contains("not allowed inside a transaction");
    run("EXEC");
    assertThat(replies.getLast()).asString().contains("EXECABORT");
  }

  private void run(final String command) {
    final List<Bytes> arguments = Stream.of(command.split(" ")).map(Bytes::of).toList();
    engine.handle(session, new CommandEngine.Request(parser.parse(arguments), arguments));
    engine.endBatch();
  }

  private static String text(final List<Bytes> command) {
    return command.stream().map(Bytes::toString).collect(Collectors.joining(" "));
  }

  private final class RecordingChannel implements ReplyChannel {

    @Override
    public void reply(final Resp reply) {
      replies.add(reply);
    }

    @Override
    public void closeAfterReplies() {}
  }

  private final class RecordingLog implements MutationLog {

    @Override
    public void append(final int database, final List<Bytes> command) {
      log.add(database + " " + text(command));
    }

    @Override
    public void flush() {}

    @Override
    public void tick() {}

    @Override
    public boolean isWritable() {
      return writable;
    }

    @Override
    public void rewrite() {}

    @Override
    public Map<String, Object> describe() {
      return Map.of();
    }

    @Override
    public void close() {}
  }
}
