#!/usr/bin/env bash
# Benchmarks Denis against a real Redis with redis-benchmark, alternating between the two servers
# so background noise affects both equally, and reports the median of each.
#
#   usage: scripts/benchmark.sh <redis-port> <denis-port> [rounds]
#
# Start both servers on the same machine first, e.g.
#   redis-server --port 6390 --save '' --appendonly no
#   java -jar target/denis.jar --port 7379 --save ''
set -eu
REDIS_PORT=${1:-6379}
DENIS_PORT=${2:-7379}
ROUNDS=${3:-3}
TESTS=set,get,incr,lpush,zadd
OUT=${BENCH_OUT:-/tmp/denis-bench.txt}

bench() {
  redis-benchmark -p "$1" -q -n 500000 -c 50 $2 -t "$TESTS" 2>&1 | tr '\r' '\n' \
    | grep 'requests per second' | sed -E 's/^([A-Z]+): ([0-9.]+).*/\1 \2/'
}

if [ "${SKIP_RUN:-0}" != 1 ]; then
  # warm up the JVM's JIT compiler before measuring
  redis-benchmark -p "$DENIS_PORT" -q -n 300000 -c 50 -t "$TESTS" > /dev/null 2>&1
  redis-benchmark -p "$DENIS_PORT" -q -n 300000 -c 50 -P 16 -t "$TESTS" > /dev/null 2>&1
  : > "$OUT"
  for mode in "" "-P 16"; do
    for _ in $(seq "$ROUNDS"); do
      bench "$DENIS_PORT" "$mode" | sed "s/^/denis${mode// /} /" >> "$OUT"
      bench "$REDIS_PORT" "$mode" | sed "s/^/redis${mode// /} /" >> "$OUT"
    done
  done
fi

python3 - "$OUT" <<'PY'
import collections, statistics, sys
rows = collections.defaultdict(list)
for line in open(sys.argv[1]):
    who, cmd, rps = line.split()
    rows[(who, cmd)].append(float(rps))
for suffix, label in (("", "no pipelining"), ("-P16", "pipeline 16")):
    print(f"--- 50 clients, {label} (median requests/sec)")
    print(f"{'cmd':6} {'Denis':>10} {'Redis':>10} {'Denis/Redis':>12}")
    for c in ["SET", "GET", "INCR", "LPUSH", "ZADD"]:
        d = statistics.median(rows[("denis" + suffix, c)])
        r = statistics.median(rows[("redis" + suffix, c)])
        print(f"{c:6} {d:>10.0f} {r:>10.0f} {d / r:>11.2f}x")
PY
