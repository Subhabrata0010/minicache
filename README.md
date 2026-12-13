# MiniCache

A small, multithreaded, in-memory key-value store written in plain Java (no external libraries).
It speaks a simple text protocol over TCP, expires keys with TTLs, evicts the least recently used
keys when it is full, and survives restarts with an append-only file.

I built it to understand how Redis-style caches work internally: concurrency, eviction,
expiry and crash recovery.

## Features

- **TCP server** with a fixed thread pool; extra clients are turned away with an error instead of hanging
- **Commands:** `SET` (with `EX` / `PXAT`), `GET`, `DEL`, `EXISTS`, `INCR`, `EXPIRE`, `TTL`, `KEYS` (with `*` and `?` patterns), `DBSIZE`, `FLUSHALL`, `INFO`, `REWRITEAOF`, `PING`, `QUIT`
- **LRU eviction** using a hand-written HashMap + doubly linked list (O(1) get, set and evict)
- **TTL expiry** done two ways: lazily when a key is read, and by a background sweeper that uses a min-heap so it only touches keys that are due
- **Sharded locking** so threads working on different keys rarely block each other
- **Persistence** with an append-only file (AOF): replay on startup, fsync once a second, torn-write repair, and compaction with `REWRITEAOF`
- **Stats** (`INFO`): hits, misses, hit rate, evictions, expired keys
- An interactive CLI client and a benchmark tool

## Architecture

```mermaid
flowchart LR
    C1[Client] --> S
    C2[Client] --> S
    C3[Client] --> S
    S["CacheServer<br/>(thread pool)"] --> H[CommandHandler]
    H --> ST[Store]
    ST --> SH1[Shard 1]
    ST --> SH2[Shard 2]
    ST --> SHN[Shard N]
    SH1 -- "write commands" --> A[(AOF file)]
    SH2 --> A
    SHN --> A
    SW[Expiry sweeper] -.-> ST
```

Each shard has its own lock, HashMap, LRU list and expiry heap:

```
 HashMap<key, Entry>          head (most recent) <-> e3 <-> e1 <-> e2 <-> tail (least recent)
 PriorityQueue<(key, time)>   sweeper pops the entries whose time has passed
```

## Getting started

Needs Java 17+ and Maven.

```bash
mvn clean package
java -jar target/minicache-1.0.0.jar                  # starts on port 6380
```

Options: `--port`, `--max-keys` (default 10000), `--shards` (default 16), `--threads` (max clients, default 100), `--aof <file>`, `--no-aof`.

In another terminal:

```bash
java -cp target/minicache-1.0.0.jar com.minicache.client.CliClient
# or just use netcat: nc localhost 6380
```

```
localhost:6380> SET name adi
OK
localhost:6380> SET session abc EX 30
OK
localhost:6380> TTL session
(integer) 30
localhost:6380> INCR visits
(integer) 1
localhost:6380> KEYS *
1) "name"
2) "session"
3) "visits"
localhost:6380> INFO
1) "keys:3"
...
```

Kill the server (even with `kill -9`), start it again, and the data is back.

## Protocol

One command per line. The first character of each reply tells the type:

| Prefix | Meaning | Example |
|---|---|---|
| `+` | status | `+OK` |
| `-` | error | `-ERR unknown command 'FOO'` |
| `:` | integer | `:42` |
| `$` | string value | `$hello` |
| `_` | nil (key not found) | `_` |
| `*N` | array, followed by N lines | `*2` then `$a` then `$b` |

It is inspired by Redis' RESP but simpler, so it is easy to read in `nc` or telnet.

## Design decisions

**Why not just `ConcurrentHashMap`?** LRU needs a reordering on every read (move to the front of the list),
so a read is also a write to shared state. A concurrent map alone cannot keep the list consistent.
Instead the keyspace is split into shards by hash, and each shard is protected by a `ReentrantLock`.

**LRU is per shard.** That makes the global order approximate (a key can be evicted from a full shard while
another shard has older keys). To keep this from hurting small caches, every shard gets at least 64 slots,
so small `--max-keys` values automatically use fewer shards (down to one, which is exact LRU).
The total capacity is always exactly `--max-keys`.

**Expiry.** Reads check the deadline first, so an expired key is never returned. A sweeper thread also runs every
100 ms and pops due keys from a min-heap. When a TTL is changed the old heap entry is not searched for and removed;
it is skipped when it comes up because the deadline no longer matches.

**Persistence.**
- A shard writes to the log while still holding its lock, so the order in the file is the order in which
  the changes were applied.
- TTLs are stored as absolute timestamps (`SET k v PXAT <millis>`), so a restart does not give keys a fresh lifetime,
  and keys that expired while the server was down stay gone.
- `INCR` is logged as a `SET` of the new value, so replay does not depend on earlier state.
- If the process dies in the middle of a write, the incomplete last line is cut off at startup.
- `REWRITEAOF` locks all shards (always in the same order, so no deadlock), writes one `SET` per live key to a temp file
  and swaps it in with an atomic move.

**Server.** Blocking sockets, one pooled thread per connected client. Simple and easy to reason about.

## Limitations

- Values are a single token (no spaces) and keys and values cannot contain newlines.
- Thread-per-connection stops being a good fit at thousands of simultaneous clients; non-blocking I/O (NIO or Netty) would be the next step.
- `REWRITEAOF` pauses all writes while it runs and has to be triggered by hand.
- The AOF is flushed to the OS on every write and fsynced once a second, so a power cut can lose up to about a second of writes.
- No authentication or TLS, and no limit on line length. Do not expose it to an untrusted network.
- If the disk write fails, the change has already been applied in memory.

## Tests

```bash
mvn test
```

58 JUnit tests, including:

- LRU order and exact capacity across shards, TTL edge cases, and a changed TTL not being cut short by its old deadline
- 8 threads incrementing one counter (no lost updates) and a mixed random workload that checks the capacity bound
- AOF restart recovery, TTL surviving a restart, torn last line, `FLUSHALL`, and compaction
- Real sockets: several clients at once, a client dropping mid-command, and the client limit

## Benchmark

```bash
java -cp target/classes com.minicache.bench.Benchmark
```

Measured on a 2-vCPU cloud VM (Intel Xeon @ 2.3 GHz), with the clients and the server on the same machine, so they compete for the same cores.
Numbers vary a lot from run to run, so these are ranges over three runs:

| Test | Result |
|---|---|
| Store only, 4 threads, 80% GET / 20% SET | about 5 to 7 million ops/sec |
| Over TCP, 20 clients, no persistence | about 160,000 to 210,000 ops/sec, average latency 90 to 120 µs |
| Over TCP, 20 clients, AOF on | about 200,000 ops/sec (no clear penalty, as the cost is dominated by the network round trip) |

Shard count (1 vs 4 vs 16) made no consistent difference on 2 cores. The critical sections are tiny and there are few cores to
contend. The effect should show up on machines with more cores. Run it on yours and compare.

## Project layout

```
src/main/java/com/minicache/
  Main.java                    startup: arguments, AOF replay, server
  core/        Store, Shard, Entry, Stats       data structures, LRU, TTL
  command/     CommandHandler                   text line -> store call -> reply
  persistence/ AofLog, WriteListener            append-only file
  server/      CacheServer                      TCP server and thread pool
  client/      CliClient                        interactive shell
  bench/       Benchmark
src/test/java/...              JUnit tests
```

## Ideas for next steps

- Non-blocking I/O server (NIO selector or Netty)
- Background AOF rewrite that does not pause writes
- Approximate global LRU or LFU eviction
- A Java client library with connection pooling
- RESP compatibility, so `redis-cli` can talk to it
