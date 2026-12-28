# Muninn

A lightweight Redis-style in-memory data store, built from scratch in Java 25 to learn how a
high-throughput single-process database works. It is not a drop-in Redis replacement.

## Status

Version 1.6. Every numbered milestone in the roadmap is implemented and tested.

## Getting started

Requires JDK 25 and Maven 3.9+.

```sh
git config core.hooksPath .githooks   # once per clone
mvn verify                            # format check, Checkstyle, build, tests
mvn fmt:format                        # apply Google Java Format
```

The build produces a single runnable jar. Any RESP2 or RESP3 client works too, including `redis-cli`.

```sh
java -jar muninn-cli/target/muninn.jar server --port 6379 --appendonly yes
java -jar muninn-cli/target/muninn.jar cli SET greeting "hello"
java -jar muninn-cli/target/muninn.jar cli          # interactive
```

Settings can also come from a file with one `name value` per line, passed as the first argument to
`server`. `CONFIG GET *` lists them.

### Accepting remote clients

Muninn listens on `127.0.0.1` unless `bind` says otherwise. Before changing that, set a password and
turn on encryption in the settings file, as passwords given on the command line show up in process
listings:

```
bind 0.0.0.0
requirepass "a long random password"
tls-keystore /etc/muninn/server.p12
tls-keystore-password "keystore password"
```

The keystore is a PKCS#12 file with the server's certificate and key. OpenSSL creates one from PEM
files, and clients then connect with `--tls`, or with `--cacert` for a private authority:

```sh
openssl pkcs12 -export -in server.crt -inkey server.key -out server.p12
MUNINN_PASSWORD=... java -jar muninn-cli/target/muninn.jar cli -h db.example.com --cacert ca.crt
```

There is one password and no per-user permissions, and failed logins are not slowed down, so use a
password that cannot be guessed.

### Adding a replica

A replica copies all data from a primary and then follows every change. It serves reads and refuses
writes. Start one with these settings, or turn a running server into one with `REPLICAOF host port`:

```
replicaof db.example.com 6379
masterauth "the primary's password"
tls-replication yes
tls-ca-cert-file /etc/muninn/ca.crt
```

If the primary fails, `REPLICAOF NO ONE` makes a replica accept writes. Replication is asynchronous,
so writes acknowledged just before the failure can be missing. `WAIT 1 1000` waits up to a second
until one replica has everything written so far.

A replica that was disconnected or restarted only fetches what it missed, and so does one that
switches to a promoted replica. This needs a snapshot or an append-only file to restart from, and the
missed changes must still fit in the primary's `repl-backlog-size`. In every other case it copies all
data again, as does a former primary holding writes that nobody else received.
`INFO replication` counts both kinds as `sync_partial_ok` and `sync_full`.

Servers from version 1.4 on can replicate each other, so they can be upgraded one by one. Going
back is not possible with the same files, as 1.4 cannot read those written during replication.

### Automatic failover

Three or more servers can elect their primary themselves. Give each of them the same list and its
own entry in it, instead of `replicaof`:

```
failover-members a.example.com:6379 b.example.com:6379 c.example.com:6379
failover-self a.example.com:6379
failover-timeout 5000
```

- The group works as long as more than half of its members can reach each other. If the primary is
  gone for `failover-timeout` milliseconds, the others replace it, usually within twice that time.
- There are never two primaries that accept writes. One that loses contact with the majority refuses
  them with `NOQUORUM`. `INFO replication` names the current primary as `failover_primary`.
- The member with the most recent data wins. Writes confirmed with `WAIT` by a majority, counting
  the primary, survive as long as the members holding them do not restart at the same time.
- The first election needs every member. If exactly one of them has data, everyone gets that data.
- Use the same persistence settings everywhere, and never delete a member's `failover-*.muninn` file
  while the others are running, as it records how that member voted.

### Notifications and off-heap storage

`notify-keyspace-events` publishes changes to keys, with the same letters and events as Redis:
`KEA` turns on everything.

`off-heap-min-length 1024` keeps strings of 1,024 bytes or more outside the Java heap. This suits
large values that are written more often than read, as measured below.

## Commands

| Group | Commands |
|---|---|
| Strings | `GET`, `GETDEL`, `GETEX`, `GETSET`, `SET`, `SETEX`, `PSETEX`, `SETNX`, `MGET`, `MSET`, `MSETNX`, `APPEND`, `STRLEN`, `GETRANGE`, `SETRANGE`, `INCR`, `DECR`, `INCRBY`, `DECRBY`, `INCRBYFLOAT` |
| Bitmaps | `SETBIT`, `GETBIT`, `BITCOUNT`, `BITPOS`, `BITOP`, `BITFIELD`, `BITFIELD_RO` |
| HyperLogLog | `PFADD`, `PFCOUNT`, `PFMERGE` |
| Lists | `LPUSH`, `RPUSH`, `LPUSHX`, `RPUSHX`, `LPOP`, `RPOP`, `BLPOP`, `BRPOP`, `LMOVE`, `RPOPLPUSH`, `BLMOVE`, `BRPOPLPUSH`, `LPOS`, `LLEN`, `LINDEX`, `LSET`, `LRANGE`, `LTRIM`, `LINSERT`, `LREM` |
| Hashes | `HSET`, `HMSET`, `HSETNX`, `HGET`, `HMGET`, `HGETALL`, `HKEYS`, `HVALS`, `HDEL`, `HEXISTS`, `HLEN`, `HSTRLEN`, `HINCRBY`, `HINCRBYFLOAT`, `HSCAN` |
| Sets | `SADD`, `SREM`, `SMEMBERS`, `SISMEMBER`, `SMISMEMBER`, `SMOVE`, `SCARD`, `SPOP`, `SRANDMEMBER`, `SINTER`, `SUNION`, `SDIFF`, `SINTERSTORE`, `SUNIONSTORE`, `SDIFFSTORE`, `SINTERCARD`, `SSCAN` |
| Sorted sets | `ZADD`, `ZINCRBY`, `ZREM`, `ZSCORE`, `ZMSCORE`, `ZRANK`, `ZREVRANK`, `ZCARD`, `ZCOUNT`, `ZRANGE`, `ZREVRANGE`, `ZRANGEBYSCORE`, `ZREVRANGEBYSCORE`, `ZRANGESTORE`, `ZREMRANGEBYRANK`, `ZREMRANGEBYSCORE`, `ZUNION`, `ZINTER`, `ZDIFF`, `ZUNIONSTORE`, `ZINTERSTORE`, `ZDIFFSTORE`, `ZPOPMIN`, `ZPOPMAX`, `ZSCAN` |
| Geo | `GEOADD`, `GEODIST`, `GEOHASH`, `GEOPOS`, `GEOSEARCH`, `GEOSEARCHSTORE`, `GEORADIUS`, `GEORADIUS_RO`, `GEORADIUSBYMEMBER`, `GEORADIUSBYMEMBER_RO` |
| Streams | `XADD`, `XLEN`, `XRANGE`, `XREVRANGE`, `XDEL`, `XTRIM`, `XSETID`, `XREAD`, `XGROUP`, `XREADGROUP`, `XACK`, `XPENDING`, `XCLAIM`, `XAUTOCLAIM`, `XINFO` |
| Keys | `DEL`, `UNLINK`, `EXISTS`, `TYPE`, `KEYS`, `SCAN`, `RANDOMKEY`, `RENAME`, `RENAMENX`, `COPY`, `TOUCH`, `EXPIRE`, `PEXPIRE`, `EXPIREAT`, `PEXPIREAT`, `TTL`, `PTTL`, `EXPIRETIME`, `PEXPIRETIME`, `PERSIST`, `OBJECT`, `MEMORY` |
| Transactions | `MULTI`, `EXEC`, `DISCARD`, `WATCH`, `UNWATCH` |
| Pub/sub | `SUBSCRIBE`, `PSUBSCRIBE`, `UNSUBSCRIBE`, `PUNSUBSCRIBE`, `PUBLISH` |
| Replication | `REPLICAOF`, `WAIT` |
| Server | `AUTH`, `HELLO`, `CLIENT`, `PING`, `ECHO`, `QUIT`, `SELECT`, `DBSIZE`, `FLUSHDB`, `FLUSHALL`, `INFO`, `SAVE`, `BGSAVE`, `BGREWRITEAOF`, `SHUTDOWN`, `LASTSAVE`, `CONFIG`, `SLOWLOG`, `COMMAND` |

## Concurrency model

I/O is concurrent, mutation is serial. Each connection gets two virtual threads, one that reads and
parses, and one that encodes and writes. Parsed commands are queued to a single execution thread
that owns all mutable state, so commands never interleave and the keyspace needs no locks. Time
stands still while a command runs, so no key can expire halfway through it.

Waiting never happens on that thread. A client blocked in `BLPOP` is only an entry in a per-key
queue that a later write wakes up. A list serves whoever has waited longest, a stream everyone. A
subscriber that falls too far behind is disconnected.

## Modules

| Module | Responsibility | Depends on |
|---|---|---|
| `muninn-core` | Exceptions, logging configuration | – |
| `muninn-store` | Keyspace, value types, expiration, eviction | core |
| `muninn-protocol` | RESP codec, command parsing | core |
| `muninn-persistence` | Snapshots and append-only file | store, protocol |
| `muninn-client` | Minimal client for integration tests | protocol |
| `muninn-server` | Connections, execution thread, dispatcher | store, protocol, persistence |
| `muninn-cli` | Server launcher and REPL | server, client |

## Roadmap

| Milestone | Scope |
|---|---|
| **M0** (done) | Build and guardrails |
| **M1** (done) | Keyspace and strings |
| **M2** (done) | Collections and encodings |
| **M3** (done) | RESP2 codec and server |
| **M4** (done) | Full data-type commands |
| **M5** (done) | Expiration |
| **M6** (done) | Eviction |
| **M7** (done) | Snapshots |
| **M8** (done) | Append-only file |
| **M9** (done) | Transactions |
| **M10** (done) | Pub/sub and blocking commands |
| **M11** (done) | Hardening, benchmarks and v1.0 |
| **M12** (done) | RESP3 |
| **M13** (done) | Keyspace notifications |
| **M14** (done) | Replication |
| **M15** (done) | Off-heap storage |
| **M16** (done) | More commands |
| **M17** (done) | Automatic failover |
| **M18** (done) | Streams and consumer groups |
| **M19** (done) | Bitmaps, HyperLogLog, geo and diagnostics |
| **M20** (done) | Partial resync after restarts and failovers |
| **M21** (done) | Strings and bitmaps changed in place |

## Design decisions

- **One execution thread instead of locks.** Transactions, `WATCH`, expiry and blocking commands are
  simple because nothing runs in between. The cost is that one core bounds all command execution.
- **Replies wait for the log.** A batch of commands is executed, written to the append-only file in
  one go, and only then answered. This is what makes `appendfsync always` affordable.
- **Logs hold effects, not requests.** Relative expiries become absolute, `SPOP` becomes `SREM`, and
  expired or evicted keys become `DEL`, so replaying gives the same state at any later time.
- **All copies share one history.** Replicas pass the primary's stream on unchanged, so an offset
  means the same on every server. It is stored with the data it belongs to. A new primary starts a
  new history from there, so changes that only the old one had can never be mistaken for its own.
- **Replicas receive that same log.** They repeat it on their own execution thread and never expire
  keys themselves. They hide expired ones and wait for the primary's `DEL`, so the copies cannot
  disagree about when a key went away.
- **Elections follow Raft, the data does not.** Voting is as strict as in Raft, so there is never a
  second primary. Copying stays asynchronous, which keeps writes fast, and `WAIT` is there for those
  that must not be lost.
- **Off-heap memory is freed explicitly.** A value read after it was freed raises an error instead of
  returning another value's bytes.
- **Sizes are estimated.** The JVM does not expose the memory of an object graph, so `maxmemory`
  works on a running estimate, checked against real measurements below.
- **A failing disk is never hidden.** Under `always` the server stops rather than acknowledge a
  write it cannot keep. Under the other policies it refuses changes until the log is writable again.

### Differences from Redis

- No Lua, clustering or per-user access rules.
- Replication uses its own protocol, so Redis and Muninn cannot replicate each other.
- `CLIENT` has no tracking, `CLIENT LIST` leaves out the fields on buffers, and `CLIENT UNPAUSE` also
  works while everything is paused. Notifications cover neither missed nor new keys (`m` and `n`).
- `SETBIT`, `BITFIELD`, `SETRANGE` and `APPEND` change long strings in place. Only the first change
  after the whole string was read or saved copies it, so alternating `GET` and `SETBIT` stays slow.
- A `BITFIELD` that writes nothing because of `OVERFLOW FAIL` does not lengthen the string.
- `PFCOUNT` counts anew on every call, at about 40,000 calls per second.
- Of `MEMORY`, only `USAGE` exists. It returns the same estimate that `maxmemory` works with.
- One port serves either encrypted or plain connections, not both.
- Snapshot files use their own format and cannot be exchanged with Redis.
- `INCRBYFLOAT` is exact, and doubles print in their shortest form.
- Streams follow Redis 8 where it differs from 7.0. A consumer created by reading or claiming sends
  no notification.
- No command has a `HELP` form.
- `SUBSCRIBE` is refused inside `MULTI`.
- When the append-only file is first turned on, it starts with the snapshot's data.

## Measurements

### Throughput compared with Redis

Measured with version 1.0. Version 1.1 came out about 5% lower in a quick comparison.

`redis-benchmark` with 50 clients and 100-byte values, against a warmed-up Muninn and Redis 7.0.15,
both without persistence. Client and server share four virtual CPUs and each figure is a single run,
so small differences mean little. Requests per second in thousands, and 99th percentile in ms.

| Command | Muninn | p99 | Redis | p99 | Muninn, 16 pipelined | p99 | Redis, 16 pipelined | p99 |
|---|---|---|---|---|---|---|---|---|
| `SET` | 136 | 0.5 | 180 | 0.2 | 978 | 2.3 | 805 | 1.7 |
| `GET` | 135 | 0.4 | 175 | 0.2 | 985 | 1.1 | 895 | 1.1 |
| `INCR` | 140 | 0.4 | 167 | 0.3 | 983 | 1.0 | 1,061 | 0.9 |
| `LPUSH` | 142 | 0.4 | 136 | 0.4 | 998 | 1.7 | 1,581 | 0.6 |
| `RPOP` | 134 | 0.4 | 154 | 0.2 | 1,223 | 1.4 | 1,569 | 0.6 |
| `HSET` | 142 | 0.4 | 184 | 0.2 | 911 | 1.3 | 864 | 1.4 |
| `ZADD` | 133 | 0.6 | 177 | 0.4 | 298 | 4.0 | 393 | 2.5 |
| `LRANGE_100` | 79 | 0.6 | 107 | 0.4 | 165 | 8.7 | 150 | 4.6 |

- Without pipelining, both spend most of their time in the kernel. Muninn hands every request from
  one thread to another and back, which costs it up to a quarter of the throughput.
- With pipelining, simple commands are on par, as parsing and encoding run in parallel. Redis stays
  clearly ahead for `LPUSH`, `RPOP` and `ZADD`.
- The slowest requests wait for the garbage collector. ZGC works while the server runs, which
  shortens those waits at the cost of throughput. To use it, start Muninn with
  `java -XX:+UseZGC -jar muninn.jar server`.

| Average and worst over all commands above | Muninn, G1 (default) | Muninn, ZGC | Redis |
|---|---|---|---|
| Thousand requests per second | 130 | 130 | 160 |
| Slowest request, ms | 20 | 8 | 2 |
| Thousand requests per second, 16 pipelined | 818 | 685 | 915 |
| Slowest request, 16 pipelined, ms | 23 | 14 | 9 |

### Off-heap storage

`redis-benchmark` with 2 KB values, 100,000 keys and 16 pipelined requests. Averages of two runs,
which differed by up to 11%.

| | On the heap | Off-heap |
|---|---|---|
| `SET`, thousand per second | 557 | 574 |
| `SET`, 99th percentile, ms | 15.3 | 6.6 |
| `GET`, thousand per second | 802 | 570 |

Writes get steadier because the garbage collector has less to move. Reads get slower because each one
copies the value back. In a separate run with 300,000 keys, the process took 1.8 GB instead of 2.5 GB.

### Memory per encoding

Heap bytes per entry for 10,000 collections of 100 small entries each, next to the store's own
estimate, which is what `maxmemory` uses. Reproduce with `EncodingMemoryReport`.

| Collection | Compact encoding | Measured | Estimated | Full encoding | Measured | Estimated |
|---|---|---|---|---|---|---|
| List | listpack | 13 | 13 | quicklist | 14 | 13 |
| Hash | listpack | 20 | 19 | hashtable | 127 | 133 |
| Set of integers | intset | 11 | 11 | hashtable | 78 | 80 |
| Set of strings | listpack | 6 | 6 | hashtable | 78 | 81 |
| Sorted set | listpack | 29 | 28 | skiplist | 132 | 132 |

Compact forms cost 5 to 13 times less than hash tables and skip lists, at the price of linear scans.
A quicklist stays cheap because each of its nodes is itself a listpack. Likewise, each node of a skip
list holds a sorted block of up to 64 entries, which also halves the time to change a score in a set
of 100,000, as most of that time goes into waiting for memory once per node.

### Eviction quality

Hit rate over a million Zipf-distributed reads of 100,000 keys. Reproduce with
`EvictionQualityReport`.

| Cache size | Exact LRU | Sampled LRU | Random |
|---|---|---|---|
| 1% of keys | 50.7% | 50.5% | 46.3% |
| 5% of keys | 66.5% | 66.3% | 62.5% |
| 10% of keys | 73.5% | 73.3% | 69.9% |
| 25% of keys | 82.9% | 82.7% | 80.2% |
| 50% of keys | 89.4% | 89.3% | 88.2% |

Sampling five keys per eviction and remembering the best sixteen stays within 0.2 points of exact
LRU, without reordering a list of every key on each read.

### Snapshot pause

Redis snapshots a forked copy of the process. The JVM cannot fork, so Muninn encodes the keyspace
into memory on the execution thread and writes the file on another. Only the encoding blocks
clients. Best of five runs with 100-byte values; reproduce with `SnapshotPauseReport`.

| Keys | File size | Pause | Background write | Load |
|---|---|---|---|---|
| 10,000 | 1.1 MB | 1.5 ms | 1.5 ms | 2 ms |
| 100,000 | 11.2 MB | 12.4 ms | 8.8 ms | 18 ms |
| 1,000,000 | 112.9 MB | 93.4 ms | 71.4 ms | 229 ms |

The pause grows linearly, at roughly 0.1 ms per thousand keys, and the encoded copy briefly needs as
much memory as the file. That is acceptable up to a few million keys. Beyond that, copy-on-write
values would shorten the pause at the cost of a more complex store.

### Durability against throughput

50 clients writing 100-byte values without pipelining, for five seconds per setting, with server and
clients sharing four virtual CPUs. "At risk" is the most acknowledged writes seen at any moment that
a power cut would have lost. Reproduce with `DurabilityReport`.

| Setting | Writes per second | Most data at risk, in writes |
|---|---|---|
| No persistence | 154,622 | everything |
| Snapshot every second | 153,008 | 173,392 |
| Append-only file, `no` | 154,769 | 450,557 and growing |
| Append-only file, `everysec` | 151,513 | 142,877 |
| Append-only file, `always` | 123,577 | 0 |

- `everysec` costs next to nothing and bounds the loss to about a second of writes. Snapshots every
  second look similar here, but each one pauses clients and rewrites the whole dataset.
- `always` stays within 20% only because all commands of a batch share one fsync. A single client
  pays for a full fsync per write. The virtual disk used here also syncs far faster than most
  physical ones, so expect a much larger gap on other hardware.
- If only the process dies, as with `kill -9`, no policy loses acknowledged writes: every command
  reaches the operating system before its reply is sent.
