#!/usr/bin/env bash
# Sends the same commands to a real Redis and to Denis and diffs the replies.
#
#   usage: scripts/compat-check.sh <redis-port> <denis-port>
#
# Replies are compared in redis-cli's typed output (--no-raw), so an integer reply where Redis
# sends a bulk string, or a nil where Redis sends an empty array, counts as a difference.
# Only deterministic commands are listed (no SPOP, RANDOMKEY, TIME, INFO, ...), and none that
# report internal encodings (OBJECT ENCODING), which differ by design.
set -u
REDIS_PORT=${1:-6379}
DENIS_PORT=${2:-7379}

read -r -d '' COMMANDS <<'EOF'
FLUSHALL
PING
PING hello
ECHO "binary\x00safe"
SET k v
GET k
SET k v2 NX
SET k v3 XX GET
SET n 10
INCR n
INCRBY n -25
DECRBY n 5
INCRBYFLOAT f 10.5
INCRBYFLOAT f 0.1
INCRBYFLOAT f -0.6
INCR k
SET big 9223372036854775807
INCR big
APPEND s Hello
APPEND s " World"
GETRANGE s 0 4
GETRANGE s -5 -1
GETRANGE s 100 200
SETRANGE s 6 Denis
SETRANGE pad 3 x
GET pad
STRLEN s
MSET a 1 b 2 c 3
MGET a b missing c
MSETNX a 9 z 9
GETDEL a
GETDEL a
SETNX b 5
EXISTS a b c missing
DEL b c missing
TYPE s
TYPE nothing
RPUSH l a b c d e
LPUSH l z
LRANGE l 0 -1
LRANGE l -3 -1
LRANGE l 5 1
LINDEX l 2
LINDEX l 100
LSET l 1 A
LSET l 100 x
LINSERT l BEFORE c C
LINSERT l AFTER nope x
LREM l 0 C
LPOS l d
LPOS l x
LTRIM l 1 -2
LRANGE l 0 -1
LPOP l
RPOP l 2
LLEN l
LMOVE l l2 LEFT RIGHT
RPOPLPUSH missing l2
BLPOP l2 0.1
BLPOP emptylist 0.1
LPOP l 0
LPUSHX nolist a
HSET h f1 v1 f2 v2
HSET h f1 v1b
HGET h f1
HGET h nope
HMGET h f1 nope f2
HSETNX h f1 x
HINCRBY h counter 5
HINCRBYFLOAT h fl 1.5
HLEN h
HEXISTS h f2
HSTRLEN h f1
HDEL h f2 nope
HINCRBY h f1 1
SADD s1 a b c d
SADD s1 a
SADD s2 c d e
SCARD s1
SISMEMBER s1 a
SMISMEMBER s1 a z
SINTERCARD 2 s1 s2
SINTERSTORE dst s1 s2
SUNIONSTORE dst2 s1 s2
SDIFFSTORE dst3 s1 s2
SMOVE s1 s2 a
SMOVE s1 s2 nope
SREM s1 b nope
SCARD s1
ZADD z 1 one 2 two 3 three
ZADD z NX 10 one 4 four
ZADD z XX CH 20 two
ZADD z GT 1 three
ZADD z LT CH 0 three
ZADD z INCR 5 one
ZADD z NX XX 1 a
ZADD z 1
ZSCORE z one
ZSCORE z nope
ZMSCORE z one nope
ZCARD z
ZRANK z four
ZREVRANK z four
ZRANK z nope
ZRANGE z 0 -1
ZRANGE z 0 -1 WITHSCORES
ZRANGE z 0 1 REV
ZRANGE z (0 4 BYSCORE
ZRANGE z +inf -inf BYSCORE REV LIMIT 1 2
ZRANGE z 0 1 LIMIT 0 1
ZREVRANGE z 0 0 WITHSCORES
ZRANGEBYSCORE z -inf +inf WITHSCORES LIMIT 1 10
ZRANGEBYSCORE z (1 (20
ZREVRANGEBYSCORE z 20 0
ZRANGEBYSCORE z abc 1
ZCOUNT z 0 5
ZCOUNT z (4 +inf
ZINCRBY z 2.5 four
ZINCRBY z 1 new
ZPOPMIN z
ZPOPMAX z 2
ZREMRANGEBYSCORE z 0 1
ZADD za 1 a 2 b 3 c
ZADD zb 10 b 20 c 30 d
ZUNIONSTORE zu 2 za zb
ZRANGE zu 0 -1 WITHSCORES
ZINTERSTORE zi 2 za zb WEIGHTS 2 1 AGGREGATE MAX
ZRANGE zi 0 -1 WITHSCORES
ZREMRANGEBYRANK zu 0 1
ZRANGE zu 0 -1
SET e1 v EX 100
TTL e1
EXPIRE e1 50 GT
EXPIRE e1 50 LT
PERSIST e1
TTL e1
TTL nothing
EXPIRE nothing 10
PEXPIRE e1 100000 NX
EXPIRE e1 10 NX XX
SET e2 v
EXPIREAT e2 1
EXISTS e2
RENAME n n2
RENAME nothing x
RENAMENX n2 s
COPY n2 n3
GET n3
MULTI
SET tx 1
INCR tx
LPUSH tx x
EXEC
GET tx
MULTI
SET tx 2
NOSUCHCOMMAND
EXEC
GET tx
DISCARD
EXEC
WATCH tx
UNWATCH
SELECT 1
SET indb1 yes
DBSIZE
SELECT 0
GET indb1
SELECT 100
PUBLISH chan msg
PUBSUB NUMSUB chan
PUBSUB NUMPAT
GET
SET a
ZADD
FLUSHDB
DBSIZE
EOF

run() {
  local port=$1
  # one connection for everything (so MULTI/EXEC and SELECT behave as in a real session);
  # an ECHO before each command labels the output so the diff is readable
  while IFS= read -r line; do
    [ -z "$line" ] && continue
    printf 'ECHO "> %s"\n%s\n' "${line//\"/\'}" "$line"
  done <<< "$COMMANDS" | redis-cli --no-raw -p "$port" 2>&1
}

run "$REDIS_PORT" > /tmp/compat-redis.txt
run "$DENIS_PORT" > /tmp/compat-denis.txt
total=$(grep -c '^"> ' /tmp/compat-redis.txt)
if diff -u /tmp/compat-redis.txt /tmp/compat-denis.txt > /tmp/compat.diff; then
  echo "compatible: all $total commands produced identical replies"
else
  differing=$(grep -c '^[-+][^-+]' /tmp/compat.diff)
  echo "differences found ($total commands, $differing differing lines):"
  cat /tmp/compat.diff
  exit 1
fi
