# Muninn

A lightweight Redis-style in-memory data store, built from scratch in Java 25 to learn how a
high-throughput single-process database works. It is not a drop-in Redis replacement.

## Status

M0 is complete: the build, conventions and guardrails exist. There is no data store yet.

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
| M1 | Keyspace and strings |
| M2 | Collections and encodings |
| M3 | RESP2 codec and server |
| M4 | Full data-type commands |
| M5 | Expiration |
| M6 | Eviction |
| M7 | Snapshots |
| M8 | Append-only file |
| M9 | Transactions |
| M10 | Pub/sub and blocking commands |
| M11 | Hardening, benchmarks and v1.0 |
| Later | RESP3, keyspace notifications, replication, off-heap storage |
