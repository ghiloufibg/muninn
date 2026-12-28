package io.github.ghiloufibg.muninn.server;

import io.github.ghiloufibg.muninn.client.MuninnClient;
import io.github.ghiloufibg.muninn.protocol.Resp;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.TreeMap;
import java.util.TreeSet;

/** Random changes across every data type, and a readable dump to compare the outcome. */
final class RandomCommands {

  private static final int KEYS_PER_TYPE = 6;

  private final Random random;

  RandomCommands(final long seed) {
    this.random = new Random(seed);
  }

  String[] next() {
    final String key = Integer.toString(random.nextInt(KEYS_PER_TYPE));
    final String item = Integer.toString(random.nextInt(300));
    final String other = Integer.toString(random.nextInt(KEYS_PER_TYPE));
    final int type = random.nextInt(6);
    final String command =
        switch (random.nextInt(55)) {
          case 0 -> "SET s" + key + " " + item;
          case 1 -> "SET s" + key + " " + item + " EX 10000";
          case 2 -> "INCRBYFLOAT s" + key + " 0.1";
          case 3 -> "APPEND s" + key + " " + item;
          case 4 -> "GETDEL s" + key;
          case 5, 6 -> "RPUSH l" + key + " " + item + " x" + item;
          case 7 -> "LPUSH l" + key + " " + "long".repeat(30);
          case 8 -> "LPOP l" + key + " 2";
          case 9 -> "LREM l" + key + " 1 " + item;
          case 10 -> "LTRIM l" + key + " 1 200";
          case 11, 12 -> "HSET h" + key + " f" + item + " " + item + " g" + item + " v";
          case 13 -> "HDEL h" + key + " f" + item;
          case 14 -> "HINCRBY h" + key + " n" + item + " 5";
          case 15, 16 -> "SADD t" + key + " " + item;
          case 17 -> "SADD t" + key + " m" + item;
          case 18 -> "SPOP t" + key + " 3";
          case 19, 20 -> "ZADD z" + key + " " + item + ".5 m" + item;
          case 22 -> "EXPIRE " + "slhtzx".charAt(type) + key + " -1";
          case 23 -> "SET s" + key + " " + item + " EXAT 1";
          case 21 -> "ZPOPMIN z" + key;
          case 24 -> "RENAME s" + key + " s" + random.nextInt(KEYS_PER_TYPE);
          case 25 -> "LMOVE l" + key + " l" + other + " LEFT RIGHT";
          case 26 -> "BLMOVE l" + key + " l" + other + " RIGHT LEFT 0.001";
          case 27 -> "GETEX s" + key + " EX 10000";
          case 28 -> "GETEX s" + key + " PERSIST";
          case 29 -> "HINCRBYFLOAT h" + key + " n" + item + " 0.1";
          case 30 -> "SMOVE t" + key + " t" + other + " " + item;
          case 31 -> "SUNIONSTORE t" + key + " t" + other + " t" + key;
          case 32 -> "ZUNIONSTORE z" + key + " 2 z" + key + " z" + other + " AGGREGATE MAX";
          case 33 -> "ZREMRANGEBYRANK z" + key + " 0 1";
          case 34 ->
              "COPY "
                  + "slhtzx".charAt(type)
                  + key
                  + " "
                  + "slhtzx".charAt(type)
                  + other
                  + " REPLACE";
          case 35 -> "EXPIRE " + "slhtzx".charAt(type) + key + " 20000 GT";
          case 36, 37, 38 -> "XADD x" + key + " * f " + item + " g x" + item;
          case 39 -> "XADD x" + key + " MAXLEN ~ 120 * f " + item;
          case 40 -> "XADD x" + key + " MAXLEN 60 * f " + item;
          case 41 -> "XGROUP CREATE x" + key + " g" + other + " 0 MKSTREAM";
          case 42, 43 ->
              "XREADGROUP GROUP g" + other + " c" + type + " COUNT 5 STREAMS x" + key + " >";
          case 44 -> "XREADGROUP GROUP g" + other + " c" + type + " COUNT 2 STREAMS x" + key + " 0";
          case 45 -> "XAUTOCLAIM x" + key + " g" + other + " c" + type + " 0 0 COUNT 3";
          case 46 ->
              random.nextInt(4) == 0
                  ? "XGROUP DELCONSUMER x" + key + " g" + other + " c" + type
                  : "XTRIM x" + key + " MAXLEN ~ 50";
          case 47 -> "SETBIT b" + key + " " + random.nextInt(500) + " " + random.nextInt(2);
          case 48 -> "BITFIELD b" + key + " INCRBY i9 #" + random.nextInt(40) + " " + item;
          case 49 -> "BITOP XOR b" + key + " b" + other + " b" + key;
          case 50 -> "PFADD p" + key + " " + item + " x" + item + " " + key;
          case 51 -> "PFMERGE p" + key + " p" + other;
          case 52 -> "GEOADD g" + key + " " + random.nextInt(180) + ".5 " + type + ".5 m" + item;
          case 53 -> "GEOSEARCHSTORE z" + key + " g" + other + " FROMLONLAT 90 3 BYRADIUS 5000 km";
          default -> "EXPIRE " + "lhtzx".charAt(random.nextInt(5)) + key + " 10000";
        };
    return command.split(" ");
  }

  static String dump(final MuninnClient client) {
    final TreeMap<String, String> contents = new TreeMap<>();
    for (final Resp element : ((Resp.ArrayReply) client.call("KEYS", "*")).elements()) {
      final String key = ((Resp.BulkString) element).value().toString();
      final Resp value =
          switch (key.charAt(0)) {
            case 's', 'b', 'p' -> client.call("GET", key);
            case 'l' -> client.call("LRANGE", key, "0", "-1");
            case 'h' -> client.call("HGETALL", key);
            case 'x' -> describeStream(client, key);
            case 't' -> client.call("SMEMBERS", key);
            default -> client.call("ZRANGE", key, "0", "-1", "WITHSCORES");
          };
      final boolean expires = !client.call("TTL", key).equals(Resp.integer(-1));
      contents.put(key, (expires ? "expires " : "stays ") + normalize(key, value));
    }
    return contents.toString();
  }

  private static Resp describeStream(final MuninnClient client, final String key) {
    final List<Resp> parts = new ArrayList<>();
    parts.add(client.call("XRANGE", key, "-", "+"));
    parts.add(client.call("XINFO", "GROUPS", key));
    for (int group = 0; group < KEYS_PER_TYPE; group++) {
      final Resp pending = client.call("XPENDING", key, "g" + group, "-", "+", "100000");
      if (pending instanceof Resp.ArrayReply rows) {
        for (final Resp row : rows.elements()) {
          final List<Resp> columns = ((Resp.ArrayReply) row).elements();
          // Leaves out how long it has been idle, which changes all the time.
          parts.add(Resp.array(columns.get(0), columns.get(1), columns.get(3)));
        }
      }
    }
    return new Resp.ArrayReply(parts);
  }

  // Tables iterate in an order that depends on their history, which is not part of the data.
  private static String normalize(final String key, final Resp value) {
    if (key.charAt(0) != 'h' && key.charAt(0) != 't') {
      return value.toString();
    }
    final int step = key.charAt(0) == 'h' ? 2 : 1;
    final List<Resp> elements = ((Resp.ArrayReply) value).elements();
    final TreeSet<String> sorted = new TreeSet<>();
    for (int i = 0; i < elements.size(); i += step) {
      sorted.add(elements.subList(i, i + step).toString());
    }
    return sorted.toString();
  }
}
