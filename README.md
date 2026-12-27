# Muninn

A lightweight Redis-style in-memory data store, built from scratch in Java 25 to learn how a
high-throughput single-process database works. It is not a drop-in Redis replacement.

## Status

Version 1.0. Every numbered milestone in the roadmap is implemented and tested.

## Getting started

Requires JDK 25 and Maven 3.9+.

```sh
git config core.hooksPath .githooks   # once per clone
mvn verify                            # format check, Checkstyle, build, tests
mvn fmt:format                        # apply Google Java Format
```

The build produces a single runnable jar. Any RESP2 client works too, including `redis-cli`.

```sh
java -jar muninn-cli/target/muninn.jar server --port 6379 --appendonly yes
java -jar muninn-cli/target/muninn.jar cli SET greeting "hello"
java -jar muninn-cli/target/muninn.jar cli          # interactive
```

Settings can also come from a file with one `name value` per line, passed as the first argument to
`server`. `CONFIG GET *` lists all of them. Muninn has no authentication or TLS, so it listens on
`127.0.0.1` unless `--bind` says otherwise.

## Commands

| Group | Commands |
|---|---|
| Strings | `GET`, `GETDEL`, `SET`, `SETEX`, `PSETEX`, `SETNX`, `MGET`, `MSET`, `APPEND`, `STRLEN`, `GETRANGE`, `SETRANGE`, `INCR`, `DECR`, `INCRBY`, `DECRBY`, `INCRBYFLOAT` |
| Lists | `LPUSH`, `RPUSH`, `LPUSHX`, `RPUSHX`, `LPOP`, `RPOP`, `BLPOP`, `BRPOP`, `LLEN`, `LINDEX`, `LSET`, `LRANGE`, `LTRIM`, `LINSERT`, `LREM` |
| Hashes | `HSET`, `HSETNX`, `HGET`, `HMGET`, `HGETALL`, `HKEYS`, `HVALS`, `HDEL`, `HEXISTS`, `HLEN`, `HINCRBY`, `HSCAN` |
| Sets | `SADD`, `SREM`, `SMEMBERS`, `SISMEMBER`, `SCARD`, `SPOP`, `SRANDMEMBER`, `SINTER`, `SUNION`, `SDIFF`, `SSCAN` |
| Sorted sets | `ZADD`, `ZINCRBY`, `ZREM`, `ZSCORE`, `ZRANK`, `ZREVRANK`, `ZCARD`, `ZCOUNT`, `ZRANGE`, `ZREVRANGE`, `ZRANGEBYSCORE`, `ZREVRANGEBYSCORE`, `ZPOPMIN`, `ZPOPMAX`, `ZSCAN` |
| Keys | `DEL`, `UNLINK`, `EXISTS`, `TYPE`, `KEYS`, `SCAN`, `RANDOMKEY`, `RENAME`, `RENAMENX`, `EXPIRE`, `PEXPIRE`, `EXPIREAT`, `PEXPIREAT`, `TTL`, `PTTL`, `PERSIST`, `OBJECT` |
| Transactions | `MULTI`, `EXEC`, `DISCARD`, `WATCH`, `UNWATCH` |
| Pub/sub | `SUBSCRIBE`, `PSUBSCRIBE`, `UNSUBSCRIBE`, `PUNSUBSCRIBE`, `PUBLISH` |
| Server | `PING`, `ECHO`, `QUIT`, `SELECT`, `DBSIZE`, `FLUSHDB`, `FLUSHALL`, `INFO`, `SAVE`, `BGSAVE`, `BGREWRITEAOF`, `SHUTDOWN`, `LASTSAVE`, `CONFIG`, `COMMAND` |

## Concurrency model

I/O is concurrent, mutation is serial. Each connection gets two virtual threads, one that reads and
parses, and one that encodes and writes. Parsed commands are queued to a single execution thread
that owns all mutable state, so commands never interleave and the keyspace needs no locks. Time
stands still while a command runs, so no key can expire halfway through it.

Waiting never happens on that thread. A client blocked in `BLPOP` is only an entry in a per-key
queue that a later write wakes up. A subscriber that falls too far behind is disconnected.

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
| Later | RESP3, keyspace notifications, replication, off-heap storage |

## Design decisions

- **One execution thread instead of locks.** Transactions, `WATCH`, expiry and blocking commands are
  simple because nothing runs in between. The cost is that one core bounds all command execution.
- **Replies wait for the log.** A batch of commands is executed, written to the append-only file in
  one go, and only then answered. This is what makes `appendfsync always` affordable.
- **Logs hold effects, not requests.** Relative expiries become absolute, `SPOP` becomes `SREM`, and
  expired or evicted keys become `DEL`, so replaying gives the same state at any later time.
- **Sizes are estimated.** The JVM does not expose the memory of an object graph, so `maxmemory`
  works on a running estimate, checked against real measurements below.
- **A failing disk is never hidden.** Under `always` the server stops rather than acknowledge a
  write it cannot keep. Under the other policies it refuses changes until the log is writable again.

### Differences from Redis

- RESP2 only, and no Lua, streams, clustering, replication or authentication.
- Snapshot files use their own format and cannot be exchanged with Redis.
- `INCRBYFLOAT` is exact, and doubles print in their shortest form.
- `SUBSCRIBE` is refused inside `MULTI`.
- When the append-only file is first turned on, it starts with the snapshot's data.

## Measurements

### Throughput compared with Redis

`redis-benchmark` with 50 clients and 100-byte values, against a warmed-up Muninn and Redis 7.0.15,
both without persistence. Client and server share four virtual CPUs and each figure is a single run,
so small differences mean little. Requests per second in thousands, and 99th percentile in ms.

| Command | Muninn | p99 | Redis | p99 | Muninn, 16 pipelined | p99 | Redis, 16 pipelined | p99 |
|---|---|---|---|---|---|---|---|---|
| `SET` | 141 | 0.5 | 182 | 0.2 | 1,000 | 2.2 | 887 | 1.6 |
| `GET` | 135 | 0.4 | 180 | 0.2 | 1,008 | 2.9 | 966 | 1.0 |
| `INCR` | 138 | 0.4 | 177 | 0.3 | 1,136 | 0.9 | 1,156 | 0.8 |
| `LPUSH` | 138 | 0.4 | 160 | 0.2 | 1,028 | 1.3 | 1,600 | 0.6 |
| `RPOP` | 132 | 0.4 | 154 | 0.2 | 1,449 | 1.3 | 1,575 | 0.6 |
| `HSET` | 139 | 0.4 | 180 | 0.2 | 1,075 | 1.2 | 1,010 | 1.2 |
| `ZADD` | 133 | 0.7 | 197 | 0.3 | 210 | 5.4 | 443 | 2.1 |
| `LRANGE_100` | 82 | 0.5 | 103 | 0.3 | 166 | 5.2 | 151 | 3.9 |

- Without pipelining, both spend most of their time in the kernel. Muninn hands every request from
  one thread to another and back, which costs it up to a third of the throughput.
- With pipelining, simple commands are on par or faster, as parsing and encoding run in parallel.
  Redis stays clearly ahead for `LPUSH`, and is twice as fast at `ZADD`.
- Tail latency is where Redis wins consistently. Its slowest request took under 8 ms in every test,
  while Muninn reached 39 ms, most likely because of garbage collection.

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
