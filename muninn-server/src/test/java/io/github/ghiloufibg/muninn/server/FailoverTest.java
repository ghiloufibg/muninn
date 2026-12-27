package io.github.ghiloufibg.muninn.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.ghiloufibg.muninn.client.MuninnClient;
import io.github.ghiloufibg.muninn.core.exception.MuninnCommandException;
import io.github.ghiloufibg.muninn.core.exception.MuninnPersistenceException;
import io.github.ghiloufibg.muninn.protocol.Resp;
import java.io.IOException;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class FailoverTest {

  private static final int MEMBERS = 3;

  @TempDir private Path directory;
  private final int[] ports = new int[MEMBERS];
  private final ServerFixture[] members = new ServerFixture[MEMBERS];

  @BeforeEach
  void choosePorts() throws IOException {
    final List<ServerSocket> reserved = new ArrayList<>();
    for (int i = 0; i < MEMBERS; i++) {
      final ServerSocket socket = new ServerSocket(0);
      reserved.add(socket);
      ports[i] = socket.getLocalPort();
    }
    for (final ServerSocket socket : reserved) {
      socket.close();
    }
  }

  @AfterEach
  void stopAll() {
    IntStream.range(0, MEMBERS).filter(i -> members[i] != null).forEach(this::stop);
  }

  @Test
  void the_group_replaces_a_dead_primary_and_takes_it_back_as_a_replica() {
    startAll();
    final int first = awaitPrimary();
    final MuninnClient client = members[first].connect();
    client.call("SET", "k", "v");
    assertThat(client.call("WAIT", "2", "5000")).isEqualTo(Resp.integer(2));

    stop(first);
    final int second = awaitPrimary();
    assertThat(second).isNotEqualTo(first);
    final MuninnClient successor = members[second].connect();
    assertThat(successor.call("GET", "k")).isEqualTo(Resp.bulk("v"));
    assertThat(successor.call("SET", "k", "w")).isEqualTo(Resp.OK);

    start(first);
    final MuninnClient returned = members[first].connect();
    ReplicationTest.await(() -> returned.call("GET", "k").equals(Resp.bulk("w")));
    assertThat(returned.call("SET", "k", "x")).asString().contains("READONLY");
    assertThat(awaitPrimary()).isEqualTo(second);
  }

  @Test
  void data_from_before_the_group_existed_is_kept() {
    final int holder = 1;
    members[holder] = ServerFixture.start(settings(holder, "", "appendonly", "yes"));
    members[holder].connect().call("SET", "old", "data");
    stop(holder);

    startAll("appendonly", "yes");
    assertThat(awaitPrimary()).isEqualTo(holder);
    for (final ServerFixture member : members) {
      final MuninnClient client = member.connect();
      ReplicationTest.await(() -> client.call("GET", "old").equals(Resp.bulk("data")));
    }

    IntStream.range(0, MEMBERS).forEach(this::stop);
    startAll("appendonly", "yes");
    assertThat(members[awaitPrimary()].connect().call("GET", "old")).isEqualTo(Resp.bulk("data"));
  }

  @Test
  void a_primary_without_a_majority_refuses_writes_but_still_reads() {
    startAll();
    final int primary = awaitPrimary();
    final MuninnClient client = members[primary].connect();
    client.call("SET", "k", "v");
    IntStream.range(0, MEMBERS).filter(i -> i != primary).forEach(this::stop);
    ReplicationTest.await(() -> client.call("SET", "k", "w").toString().contains("NOQUORUM"));
    assertThat(client.call("GET", "k").toString()).isNotEqualTo(Resp.NullReply.BULK.toString());

    start((primary + 1) % MEMBERS);
    ReplicationTest.await(() -> client.call("SET", "k", "x").equals(Resp.OK));
  }

  @Test
  void roles_cannot_be_changed_by_hand() {
    startAll();
    final MuninnClient client = members[awaitPrimary()].connect();
    assertThat(client.call("REPLICAOF", "NO", "ONE")).asString().contains("elects");
    assertThat(client.call("REPLICAOF", "localhost", "1")).asString().contains("elects");
  }

  @Test
  void members_with_other_settings_and_strangers_are_turned_away() {
    startAll();
    final int primary = awaitPrimary();
    final MuninnClient client = members[primary].connect();
    final String group = group() + "/" + 9_999;
    assertThat(client.call(vote(group, ports[(primary + 1) % MEMBERS])))
        .asString()
        .contains("settings differ");
    try (ServerFixture alone = ServerFixture.start()) {
      assertThat(alone.connect().call(vote(group, 1))).asString().contains("no failover group");
    }
    assertThat(client.call("REPLMEMBER", group, "nowhere", "VOTE", "1", "1", "1", "0"))
        .asString()
        .contains("syntax");
    assertThat(awaitPrimary()).isEqualTo(primary);
  }

  @Test
  void a_password_is_used_between_members() {
    startAll("requirepass", "secret", "masterauth", "secret");
    ReplicationTest.await(
        () ->
            IntStream.range(0, MEMBERS)
                .anyMatch(
                    i -> {
                      final MuninnClient client = members[i].connect();
                      client.call("AUTH", "secret");
                      return client.call("SET", "k", "v").equals(Resp.OK);
                    }));
  }

  @Test
  void wrong_settings_are_refused() {
    assertRefused("at least three", "failover-members", "a:1 b:2", "failover-self", "a:1");
    assertRefused("at least three", "failover-members", "a:1 a:1 b:2", "failover-self", "a:1");
    assertRefused("one of", "failover-members", "a:1 b:2 c:3", "failover-self", "d:4");
    assertRefused("host:port", "failover-members", "a:1 b:2 c", "failover-self", "a:1");
    assertRefused("host:port", "failover-members", "a:1 b:2 c:3");
    assertRefused(
        "combined", "failover-members", "a:1 b:2 c:3", "failover-self", "a:1", "replicaof", "a 1");
  }

  @Test
  void a_damaged_ballot_stops_the_server_from_starting() throws IOException {
    Files.createDirectories(directory.resolve("0"));
    Files.writeString(directory.resolve("0").resolve("failover-" + ports[0] + ".muninn"), "junk");
    assertThatThrownBy(() -> start(0))
        .isInstanceOf(MuninnPersistenceException.class)
        .hasMessageContaining("damaged");
  }

  private static void assertRefused(final String reason, final String... settings) {
    assertThatThrownBy(() -> ServerConfig.of(settings))
        .isInstanceOf(MuninnCommandException.class)
        .hasMessageContaining(reason);
  }

  private static String[] vote(final String group, final int senderPort) {
    return new String[] {
      "REPLMEMBER", group, "127.0.0.1:" + senderPort, "VOTE", "99", "99", "0", "1"
    };
  }

  private void startAll(final String... extra) {
    IntStream.range(0, MEMBERS).forEach(i -> start(i, extra));
  }

  private void start(final int index, final String... extra) {
    members[index] = ServerFixture.start(settings(index, group(), extra));
  }

  private void stop(final int index) {
    members[index].close();
    members[index] = null;
  }

  private String[] settings(final int index, final String group, final String... extra) {
    final Path own = directory.resolve(Integer.toString(index));
    try {
      Files.createDirectories(own);
    } catch (final IOException failure) {
      throw new MuninnPersistenceException("could not create " + own, failure);
    }
    final List<String> settings =
        new ArrayList<>(
            List.of(
                "port",
                Integer.toString(ports[index]),
                "dir",
                own.toString(),
                "failover-members",
                group,
                "failover-self",
                "127.0.0.1:" + ports[index],
                "failover-timeout",
                "500"));
    settings.addAll(List.of(extra));
    return settings.toArray(String[]::new);
  }

  private String group() {
    return Arrays.stream(ports)
        .mapToObj(port -> "127.0.0.1:" + port)
        .collect(Collectors.joining(" "));
  }

  private int awaitPrimary() {
    ReplicationTest.await(() -> findPrimary() >= 0);
    return findPrimary();
  }

  private int findPrimary() {
    return IntStream.range(0, MEMBERS)
        .filter(i -> members[i] != null)
        .filter(
            i -> {
              try (MuninnClient client =
                  MuninnClient.connect("127.0.0.1", ports[i], ServerFixture.TIMEOUT)) {
                return ReplicationTest.info(client, "failover_accepts_writes").equals("1");
              }
            })
        .findFirst()
        .orElse(-1);
  }
}
