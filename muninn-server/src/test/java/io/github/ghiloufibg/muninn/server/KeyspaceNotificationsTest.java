package io.github.ghiloufibg.muninn.server;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.ghiloufibg.muninn.client.MuninnClient;
import io.github.ghiloufibg.muninn.protocol.Resp;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

class KeyspaceNotificationsTest {

  private static final String END = "done end-of-test";

  private static final List<String> COMMANDS =
      List.of(
          "SET s 1",
          "SET s 2 EX 100",
          "SET s 3",
          "SET s 4 NX",
          "SETNX s 1",
          "SETNX n 1",
          "SETEX x 100 v",
          "PSETEX x 100000 v",
          "MSET a 1 b 2",
          "APPEND a x",
          "SETRANGE a 1 y",
          "SETRANGE none 0",
          "INCR n",
          "DECRBY n 5",
          "INCRBYFLOAT n 1.5",
          "INCR a",
          "GETDEL b",
          "GETDEL none",
          "GET s",
          "SET s 9 GET",
          "EXPIRE s 100",
          "PERSIST s",
          "PERSIST s",
          "EXPIRE s -1",
          "EXPIRE none 5",
          "RPUSH l 1 2 3 4 5",
          "LPUSH l 0",
          "LPUSHX none 1",
          "LSET l 0 z",
          "LINSERT l BEFORE z y",
          "LINSERT l BEFORE nope y",
          "LREM l 0 y",
          "LREM l 0 y",
          "LTRIM l 0 3",
          "LTRIM l 0 -1",
          "LPOP l",
          "RPOP l",
          "BLPOP l 1",
          "LPOP l 9",
          "RPUSH l 1",
          "LTRIM l 5 9",
          "HSET h f 1 g 2",
          "HSETNX h f 1",
          "HSETNX h i 1",
          "HINCRBY h f 1",
          "HDEL h f nope",
          "HDEL h nope",
          "HDEL h g i",
          "SADD t a b c",
          "SADD t a",
          "SREM t a",
          "SREM t z",
          "SPOP t 9",
          "SPOP t",
          "ZADD z 1 a 2 b 3 c",
          "ZADD z 1 a",
          "ZADD z XX 5 none",
          "ZINCRBY z 1 a",
          "ZREM z a",
          "ZREM z a",
          "ZPOPMIN z",
          "ZPOPMAX z",
          "ZPOPMAX z",
          "RENAME a a2",
          "SET a 1",
          "RENAME a a2",
          "RENAMENX a2 s",
          "RENAMENX s n",
          "DEL s n none",
          "UNLINK x",
          "LPUSH n x",
          "SET n str",
          "SELECT 1",
          "SET other 1",
          "FLUSHALL",
          "SELECT 0",
          "FLUSHALL",
          "GETSET a 1",
          "GETEX a",
          "GETEX a EX 100",
          "GETEX a PERSIST",
          "GETEX a PERSIST",
          "GETEX a EXAT 1",
          "MSETNX a 1 b 2",
          "MSETNX b 1 c 2",
          "EXPIRE a 100 XX",
          "EXPIRE a 100 NX",
          "COPY a c",
          "COPY b c",
          "COPY b c REPLACE",
          "TOUCH a",
          "RPUSH l 1 2 3",
          "LMOVE l m LEFT RIGHT",
          "LMOVE l l LEFT RIGHT",
          "RPOPLPUSH l m",
          "BLMOVE l m RIGHT LEFT 0",
          "BRPOPLPUSH m m 0",
          "HMSET h a 1 b 2",
          "HINCRBYFLOAT h a 1.5",
          "SADD s a b c",
          "SADD t b c d",
          "SMOVE s t a",
          "SMOVE s t b",
          "SMOVE s t nope",
          "SMOVE t t c",
          "SMOVE s t c",
          "SADD s a b",
          "SINTERSTORE r s t",
          "SUNIONSTORE r s t",
          "SDIFFSTORE r s t",
          "SDIFFSTORE r s t",
          "ZADD z 1 a 2 b 3 c 4 d",
          "ZUNIONSTORE y 1 z",
          "ZINTERSTORE y 1 z",
          "ZDIFFSTORE y 1 z",
          "ZRANGESTORE y z 0 1",
          "ZRANGESTORE y z 8 9",
          "ZRANGESTORE y z 8 9",
          "ZREMRANGEBYRANK z 0 0",
          "ZREMRANGEBYRANK z 8 9",
          "ZREMRANGEBYSCORE z 2 2",
          "ZREMRANGEBYSCORE z 0 9",
          "FLUSHALL",
          "XADD x 1-1 a 1",
          "XADD x MAXLEN 1 2-1 a 1",
          "XADD x MAXLEN 9 3-1 a 1",
          "XADD none NOMKSTREAM 3-1 a 1",
          "XTRIM x MAXLEN 1",
          "XTRIM x MAXLEN 1",
          "XGROUP CREATE x g 0",
          "XGROUP CREATE y g 0 MKSTREAM",
          "XGROUP CREATECONSUMER x g c",
          "XGROUP CREATECONSUMER x g c",
          "XREADGROUP GROUP g c STREAMS x >",
          "XCLAIM x g c 0 3-1",
          "XACK x g 3-1",
          "XGROUP SETID x g 0",
          "XGROUP DELCONSUMER x g c",
          "XGROUP DESTROY x g",
          "XGROUP DESTROY x g",
          "XDEL x 3-1",
          "XDEL x 3-1",
          "XSETID x 9-1",
          "SETBIT b 3 1",
          "SETBIT b 3 1",
          "BITFIELD b SET u8 0 5 GET u8 0",
          "BITFIELD b GET u8 0",
          "BITOP NOT c b",
          "BITOP OR c none",
          "PFADD p a",
          "PFADD p a",
          "PFMERGE q p",
          "GEOADD g 13.3 38.1 palermo 15 37.5 catania",
          "GEOSEARCHSTORE d g FROMMEMBER palermo BYRADIUS 500 km",
          "GEOSEARCHSTORE d g FROMMEMBER palermo BYRADIUS 500 km STOREDIST",
          "GEORADIUS d2 13 38 500 km STORE d",
          "GEORADIUS g 13 38 500 km STORE d",
          "MULTI",
          "SET a 1",
          "DEL a",
          "EXEC");

  @Test
  void the_same_events_are_published_as_by_a_real_redis() throws IOException, InterruptedException {
    try (ServerFixture fixture = ServerFixture.start();
        RedisServerProcess redis = RedisServerProcess.start();
        MuninnClient commands = redis.connect();
        MuninnClient subscriber = redis.connect()) {
      final List<String> expected = record(commands, subscriber);
      assertThat(record(fixture.connect(), fixture.connect())).isEqualTo(expected);
      assertThat(expected).hasSizeGreaterThan(100);
    }
  }

  @Test
  void only_the_chosen_kinds_are_published() {
    final EngineHarness harness = new EngineHarness();
    final EngineHarness.Client client = harness.connect();
    final EngineHarness.Client subscriber = harness.connect();
    subscriber.run("PSUBSCRIBE __key*");
    client.run("SET a 1");
    client.run("CONFIG SET notify-keyspace-events Kx");
    client.run("SET a 1 PX 10");
    client.run("LPUSH l 1");
    assertThat(subscriber.pushed()).isEmpty();

    harness.advanceMillis(11);
    client.run("GET a");
    assertThat(subscriber.pushed()).singleElement().asString().contains("__keyspace@0__:a");
    assertThat(client.run("CONFIG SET notify-keyspace-events Kq")).asString().contains("letters");
    assertThat(client.run("CONFIG GET notify-keyspace-events")).asString().contains("Kx");
  }

  @Test
  void evictions_are_published() {
    final EngineHarness harness = new EngineHarness();
    final EngineHarness.Client client = harness.connect();
    final EngineHarness.Client subscriber = harness.connect();
    subscriber.run("SUBSCRIBE __keyevent@0__:evicted");
    client.run("CONFIG SET notify-keyspace-events Ee");
    client.run("CONFIG SET maxmemory-policy allkeys-lru");
    client.run("SET a 1");
    client.run("CONFIG SET maxmemory 1");
    client.run("SET b 1");
    assertThat(subscriber.pushed()).isNotEmpty();
  }

  private static List<String> record(final MuninnClient client, final MuninnClient subscriber) {
    client.call("CONFIG", "SET", "notify-keyspace-events", "AKE");
    subscriber.call("PSUBSCRIBE", "*");
    COMMANDS.forEach(command -> client.call(command.split(" ")));
    client.call("PUBLISH", "done", "end-of-test");
    final List<String> events = new ArrayList<>();
    String event = describe(subscriber.read());
    while (!event.equals(END)) {
      events.add(event);
      event = describe(subscriber.read());
    }
    return events;
  }

  private static String describe(final Resp message) {
    return ((Resp.ArrayReply) message)
        .elements().stream()
            .skip(2)
            .map(element -> ((Resp.BulkString) element).value().toString())
            .collect(Collectors.joining(" "));
  }
}
