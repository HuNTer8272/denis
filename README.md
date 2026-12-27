<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="assets/logo-dark.svg">
    <img src="assets/logo-light.svg" alt="Denis" width="420">
  </picture>
</p>

<p align="center"><b>A Redis-compatible in-memory data store, written from scratch in Java 21.</b></p>

<p align="center">
  <a href="https://github.com/HuNTer8272/denis/actions/workflows/ci.yml"><img src="https://github.com/HuNTer8272/denis/actions/workflows/ci.yml/badge.svg" alt="CI"></a>
  <img src="https://img.shields.io/badge/Java-21-orange" alt="Java 21">
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-MIT-blue.svg" alt="License: MIT"></a>
</p>

Denis speaks RESP, the Redis wire protocol, so the real `redis-cli`, `redis-benchmark` and existing client
libraries such as Jedis connect to it unchanged. It implements 159 commands across strings, lists, hashes,
sets and sorted sets, with key expiry, pub/sub, transactions, blocking pops, AOF and snapshot persistence,
memory limits with LRU/LFU eviction, and master-replica replication with partial resync and failover.

No dependencies: the server is plain JDK (`java.nio` for networking). Jedis is used only by the tests.

```
$ redis-cli -p 7379
127.0.0.1:7379> ZADD board 100 alice 85 bob 92 carol
(integer) 3
127.0.0.1:7379> ZREVRANGE board 0 -1 WITHSCORES
1) "alice"
2) "100"
3) "carol"
4) "92"
5) "bob"
6) "85"
```

## Contents

- [Quick start](#quick-start)
- [Features](#features)
- [Architecture](#architecture)
- [Design decisions](#design-decisions)
- [Compatibility](#compatibility)
- [Performance](#performance)
- [Testing](#testing)
- [Configuration](#configuration)
- [Project layout](#project-layout)

## Quick start

Requires JDK 21. The Maven wrapper downloads Maven on first use.

```bash
./mvnw package                      # build target/denis.jar and run the tests
java -jar target/denis.jar          # listen on 6379, like redis-server
java -jar target/denis.jar --port 7379 --appendonly yes --maxmemory 100mb --maxmemory-policy allkeys-lru
java -jar target/denis.jar denis.conf
```

Then connect with any Redis client: `redis-cli -p 7379`.

With Docker:

```bash
docker build -t denis .
docker run -p 6379:6379 -v denis-data:/data denis
```

## Features

| Area | What is implemented |
|---|---|
| **Strings** | `GET` `SET` (with `NX` `XX` `GET` `EX` `PX` `EXAT` `PXAT` `KEEPTTL`) `MGET` `MSET` `MSETNX` `INCR` `INCRBY` `INCRBYFLOAT` `DECR` `DECRBY` `APPEND` `GETRANGE` `SETRANGE` `STRLEN` `GETDEL` `GETEX` `GETSET` `SETNX` `SETEX` `PSETEX` |
| **Lists** | `LPUSH` `RPUSH` `LPOP` `RPOP` (with count) `LRANGE` `LINDEX` `LSET` `LINSERT` `LREM` `LTRIM` `LPOS` `LMOVE` `RPOPLPUSH`, blocking `BLPOP` `BRPOP` `BLMOVE` `BRPOPLPUSH` |
| **Hashes** | `HSET` `HGET` `HMGET` `HGETALL` `HDEL` `HINCRBY` `HINCRBYFLOAT` `HKEYS` `HVALS` `HLEN` `HEXISTS` `HSETNX` `HSTRLEN` `HRANDFIELD` `HSCAN` |
| **Sets** | `SADD` `SREM` `SMEMBERS` `SISMEMBER` `SMISMEMBER` `SCARD` `SPOP` `SRANDMEMBER` `SMOVE` `SINTER` `SUNION` `SDIFF` (and `*STORE`) `SINTERCARD` `SSCAN` |
| **Sorted sets** | `ZADD` (with `NX` `XX` `GT` `LT` `CH` `INCR`) `ZRANGE` (by rank or score, `REV`, `LIMIT`, `WITHSCORES`) `ZRANK` `ZREVRANK` `ZSCORE` `ZMSCORE` `ZINCRBY` `ZCOUNT` `ZPOPMIN` `ZPOPMAX` `ZREMRANGEBYRANK` `ZREMRANGEBYSCORE` `ZUNIONSTORE` `ZINTERSTORE` (with `WEIGHTS`, `AGGREGATE`) `ZSCAN` and more |
| **Keys** | `DEL` `EXISTS` `EXPIRE` family (with `NX` `XX` `GT` `LT`) `TTL` `PTTL` `PERSIST` `TYPE` `KEYS` `SCAN` (with `MATCH` `COUNT` `TYPE`) `RENAME` `COPY` `RANDOMKEY` `OBJECT` `MEMORY USAGE`, 16 databases with `SELECT` |
| **Expiry** | Lazy expiry on access plus an active sampler that deletes expired keys nobody reads |
| **Pub/Sub** | `SUBSCRIBE` `PSUBSCRIBE` (glob patterns) `PUBLISH` `PUBSUB CHANNELS/NUMSUB/NUMPAT` |
| **Transactions** | `MULTI` `EXEC` `DISCARD`, optimistic locking with `WATCH` |
| **Persistence** | Append-only file with `appendfsync always/everysec/no`, background AOF rewrite, truncated-AOF repair; point-in-time snapshots (`SAVE`, `BGSAVE`, save points, save on shutdown) |
| **Replication** | `REPLICAOF`, full sync, live command streaming, partial resync from a backlog, `WAIT`, `ROLE`, read-only replicas, chained replicas, failover with `REPLICAOF NO ONE` |
| **Memory** | `maxmemory` with `noeviction`, `allkeys-lru`, `volatile-lru`, `allkeys-lfu`, `volatile-lfu`, `allkeys-random`, `volatile-random`, `volatile-ttl` |
| **Server** | `INFO`, `CONFIG GET/SET`, `CLIENT LIST/KILL/SETNAME/...`, `MONITOR`, `AUTH` / `requirepass`, `COMMAND`, `HELLO`, `SHUTDOWN`, idle-client `timeout`, pipelining, inline commands |

## Architecture

```mermaid
flowchart LR
    C1[redis-cli] --> EL
    C2[Jedis / any client] --> EL
    subgraph Denis
        EL["Event loop<br/>(java.nio Selector, 1 thread)"] --> P[RESP parser]
        P --> D["Dispatcher<br/>arity · auth · MULTI · OOM · READONLY"]
        D --> H[Command handlers]
        H --> DB[(16 databases)]
        H --> PROP[Propagation]
        PROP --> AOF[AOF buffer]
        PROP --> RS[Replication stream]
        RS --> BL[Backlog ring buffer]
        AOF -.fsync / rewrite.-> BIO["Background I/O thread"]
        SNAP[Snapshots] -.write file.-> BIO
    end
    RS --> R1[Replica]
    RS --> R2[Replica]
```

Every command runs on a single event-loop thread, as in Redis. One iteration of the loop:

1. **beforeSleep:** resume clients that were just unblocked, write the AOF buffer to disk (and fsync with
   `appendfsync always`), then write the buffered replies to the client sockets.
2. **select:** wait for socket readiness or the next timer.
3. **read:** for each readable socket, parse every complete RESP command in the buffer and execute it.
4. **tasks:** run results posted by the background I/O thread and the replica-link thread.
5. **cron** (10 times a second): active expiry, snapshot save points, replication heartbeats, idle clients.

Writing replies only after the AOF flush means that with `appendfsync always` a client never receives a reply
for a write that is not yet on disk.

## Design decisions

These are the parts I found most interesting to build, and the trade-offs behind them.

**One thread for all commands.** With every command on one thread, the data structures need no locks and every
command is atomic, which is what makes `MULTI`/`EXEC` and `WATCH` simple. Throughput comes from never blocking
that thread: sockets are non-blocking, and slow disk work (fsync, writing snapshot files) is handed to a
background thread.

**A skip list with spans for sorted sets.** A sorted set is a hash map (member → score, for O(1) `ZSCORE`) plus
a skip list ordered by (score, member). Each forward pointer stores a *span*, the number of nodes it jumps
over, so rank queries (`ZRANK`, `ZRANGE 5000 5010`, `ZCOUNT`) are O(log n) walks instead of scans. It follows the
`zskiplist` in Redis's `t_zset.c`: 32 levels, promotion probability ¼, and a backward pointer for reverse ranges.
See [`SkipList.java`](src/main/java/denis/types/SkipList.java).

**Keys in a dense array as well as a hash map.** Each database keeps its keys in a hash map and also in an
array, where a delete moves the last key into the hole. That gives O(1) uniform random sampling, which three
features need: the active-expiry sampler, `RANDOMKEY`, and approximated LRU/LFU eviction. It also makes `SCAN`
cursors safe: walking the array from the top down, any key moved by a delete comes from a position already
visited, so every key present for the whole scan is returned. Redis gets the same guarantee from reverse-binary
cursor iteration over its hash table; Denis gets it from the array.

**Approximated LRU and LFU.** Exact LRU needs a linked list updated on every read. Like Redis, Denis samples a
few random keys, keeps the 16 best eviction candidates in a pool, and evicts the best one. LFU uses an 8-bit
logarithmic (Morris) counter that decays over time, so a key that was popular an hour ago does not stay
protected for ever.

**Expiry: lazy plus active.** A key with a TTL is deleted when someone touches it after its deadline (lazy), and
a sampler deletes expired keys nobody reads. It tests 20 random keys with a TTL, repeats while more than 25%
of a sample was expired, and stops after a small time budget.

**Propagate effects, not commands.** Everything sent to the AOF and to replicas must replay the same way later.
So `EXPIRE k 60` is logged as `PEXPIREAT k <absolute ms>`, `SPOP` as `SREM` of the members actually popped,
a served `BLPOP` as `LPOP`, `INCRBYFLOAT` as a `SET` of the result, and `SET ... EX` as `SET ... PXAT`.
Transactions are wrapped in `MULTI`/`EXEC` so a replica applies them atomically too.

**Background saves without `fork()`.** Redis takes snapshots in a forked child process that shares memory
copy-on-write. The JVM cannot fork, so Denis serializes the dataset on the event loop (a fast in-memory pass that
gives a consistent point-in-time image) and lets the background thread do the slow part: writing, fsyncing and
atomically renaming the file. The loop pauses only for the serialization. The AOF rewrite works the same way;
commands that run during the rewrite are also collected in a rewrite buffer and appended before the new file
atomically replaces the old one.

**Replication with PSYNC.** The master numbers every byte of its replication stream. A new replica receives
`+FULLRESYNC <replid> <offset>`, a snapshot, and then the live stream. Recent stream bytes are also kept in a ring
buffer (the backlog), so a replica that reconnects after a short drop asks for `PSYNC <replid> <offset>` and gets
`+CONTINUE` plus only the bytes it missed. When a replica is promoted with `REPLICAOF NO ONE`, it starts a new
replication id but remembers the old one (`replid2`). The old master can then rejoin as its replica with a
partial resync instead of a full copy. Replicas never expire keys on their own: they hide logically expired keys
from reads and wait for the master's `DEL`, so they can never diverge from the master.

## Compatibility

Denis is checked against the real thing in three ways:

- **Real tools.** The stock `redis-cli` (interactive, `--scan`, `--pipe` mass insertion, `MONITOR`, `SUBSCRIBE`)
  and `redis-benchmark` work against Denis.
- **A real client library.** The integration tests talk to Denis exclusively through Jedis.
- **Reply-by-reply diffing.** [`scripts/compat-check.sh`](scripts/compat-check.sh) sends the same 170 commands,
  including edge cases and error paths, to a real Redis (8.0.5) and to Denis, and diffs the typed replies.
  Result: **all 170 replies identical**, error messages included.

Not implemented: RESP3 (`HELLO 3` is declined, so clients fall back to RESP2), Lua scripting, streams,
HyperLogLog, bitmaps, geo commands, cluster mode, ACL users other than `default`, lexicographic ranges (`BYLEX`),
and `SWAPDB`. Snapshots use Denis's own file format, not Redis's RDB format. Replication works between
Denis instances.

## Performance

`redis-benchmark`, 50 clients, 500,000 requests per test, Denis and Redis 8.0.5 running side by side on the
same machine (Intel i5-11400H, WSL2 Ubuntu, OpenJDK 21), alternating between the servers over 3 rounds.
Median requests per second:

| Command | Denis | Redis | | Denis, pipeline 16 | Redis, pipeline 16 |
|---|---:|---:|---|---:|---:|
| SET | 25,015 | 30,800 | | 293,772 | 215,889 |
| GET | 27,983 | 32,352 | | 374,532 | 260,960 |
| INCR | 20,390 | 29,881 | | 242,718 | 238,095 |
| LPUSH | 20,892 | 32,973 | | 194,628 | 135,245 |
| ZADD | 32,121 | 35,167 | | 283,447 | 217,391 |

Without pipelining, Denis reaches about 60–90% of Redis's throughput. With pipelining it kept up with or beat
Redis in this setup. Treat these as indicative only: on a laptop under WSL2 absolute numbers moved by 2–3× between
runs, the JVM needs a warm-up before its JIT compiler reaches full speed, and Redis on a dedicated Linux server
would do better than here. Reproduce with [`scripts/benchmark.sh`](scripts/benchmark.sh).

## Testing

```bash
./mvnw test
```

61 tests: randomized unit tests that check the skip list, ring-buffer list and set against reference
implementations over tens of thousands of random operations, plus integration tests that start real servers
on random ports and drive them with Jedis:

- **Commands:** every data type, option flags, error replies, `SCAN` completeness while keys are deleted,
  blocking pops served in arrival order.
- **Persistence:** restart from the AOF and from snapshots, AOF rewrite racing with writes, repair of a
  truncated AOF, `appendfsync always` durability, effect-based logging of `SPOP`/`BLPOP`/`INCRBYFLOAT`.
- **Replication:** full sync, streaming across databases, `WAIT`, partial resync after a dropped link,
  failover without a full resync, master-driven expiry, chained replicas.
- **Eviction:** LRU keeps a hot set alive, `noeviction` OOM errors, `volatile-ttl`, LFU.
- **Connections:** `AUTH`, raw inline and pipelined protocol, protocol errors, `CLIENT KILL`, idle timeout.

## Configuration

Options can be given in a config file (same syntax as `redis.conf`), as `--name value` on the command line,
or at runtime with `CONFIG SET`. See [`denis.conf`](denis.conf) for an annotated example.

| Option | Default | |
|---|---|---|
| `port` / `bind` | `6379` / `0.0.0.0` | |
| `dir` / `dbfilename` | `.` / `dump.rdb` | where snapshots and the AOF are written |
| `save` | `3600 1 300 100 60 10000` | snapshot after N seconds if at least M changes; `""` disables |
| `appendonly` / `appendfsync` | `no` / `everysec` | AOF on/off and fsync policy (`always`, `everysec`, `no`) |
| `maxmemory` / `maxmemory-policy` | `0` / `noeviction` | memory limit (e.g. `100mb`) and eviction policy |
| `maxmemory-samples` | `5` | keys sampled per eviction |
| `replicaof` | | `host port` to start as a replica |
| `requirepass` / `masterauth` | | password for clients / for connecting to a master |
| `repl-backlog-size` | `1mb` | how much stream history a reconnecting replica can catch up from |
| `timeout` | `0` | close idle clients after N seconds |
| `databases` / `hz` / `maxclients` / `loglevel` | `16` / `10` / `10000` / `notice` | |

## Project layout

```
src/main/java/denis/
  Main.java                 entry point and startup banner
  server/                   event loop, server, client state, config, pub/sub
  protocol/                 incremental RESP parser
  commands/                 command table and one class per command family
  db/                       databases, lazy/active expiry, memory estimation, eviction
  types/                    ring-buffer list, set, hash, skip list, sorted set
  persistence/              AOF, snapshot format, save/rewrite coordination
  replication/              PSYNC master/replica logic and the backlog
scripts/
  compat-check.sh           reply-by-reply diff against a real Redis
  benchmark.sh              redis-benchmark comparison
```

About 8,400 lines of Java in the server and 1,500 in the tests.

## License

[MIT](LICENSE)
