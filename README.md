# Muninn

A lightweight Redis-style in-memory data store, built from scratch in Java 25 to learn how a
high-throughput single-process database works. It is not a drop-in Redis replacement.

## Status

Milestones marked done in the roadmap are implemented and tested.

## Getting started

Requires JDK 25 and Maven 3.9+.

```sh
git config core.hooksPath .githooks   # once per clone
mvn verify                            # format check, Checkstyle, build, tests
mvn fmt:format                        # apply Google Java Format
```

## Concurrency model

I/O is concurrent, mutation is serial. Each connection gets a virtual thread that reads, parses and
encodes. Parsed commands are queued to a single execution thread that owns all mutable state, so
commands never interleave and the keyspace needs no locks.

Waiting never happens on that thread. A client blocked in `BLPOP` is only an entry in a per-key queue
that a later write wakes up. A subscriber that falls too far behind is disconnected.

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
| M11 | Hardening, benchmarks and v1.0 |
| Later | RESP3, keyspace notifications, replication, off-heap storage |

## Measurements

### Memory per encoding

Heap bytes per entry for 10,000 collections of 100 small entries each, next to the store's own
estimate, which is what `maxmemory` will use. Reproduce with `EncodingMemoryReport`.

| Collection | Compact encoding | Measured | Estimated | Full encoding | Measured | Estimated |
|---|---|---|---|---|---|---|
| List | listpack | 13 | 13 | quicklist | 14 | 13 |
| Hash | listpack | 20 | 19 | hashtable | 127 | 133 |
| Set of integers | intset | 11 | 11 | hashtable | 78 | 80 |
| Set of strings | listpack | 6 | 6 | hashtable | 78 | 81 |
| Sorted set | listpack | 29 | 28 | skiplist | 211 | 199 |

Compact forms cost 6 to 13 times less than hash tables and skip lists, at the price of linear scans.
A quicklist stays cheap because each of its nodes is itself a listpack.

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
