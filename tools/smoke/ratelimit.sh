#!/usr/bin/env bash
# Exercises the per-team rate limits over real HTTP (RL-01 section 8, the gateway-smoke skill).
# Needs gateway-app (profile `local`), mock-provider and compose Postgres and Redis already running; it never starts or
# stops either app, and it resets the mock. It calls no real provider.
# Usage, from anywhere: bash tools/smoke/ratelimit.sh
# Optional environment:
#   GATEWAY, MOCK   base URLs, default http://127.0.0.1:8080 and http://127.0.0.1:8090
#   GATEWAY2        a second gateway on the same Postgres and Redis; turns on scenario 11
#   GATEWAY_LOG     the gateway's log file; turns on scenario 13 and the log half of scenario 12
#   REDIS_FAULT=1   runs scenario 12: stops, starts, pauses and unpauses compose Redis, then leaves it running
#   SMOKE_ADMIN_KEY the admin key, default the `local` profile's fake
# Prints "PASS <check>", "SKIP <check>: <why>", "INFO <check>: <value>" or "FAIL <check>: <evidence>" per check, runs
# every check and exits 1 if any failed. It takes about a minute, 12 s of it one wait for a limit.
# Each run leaves about 15 teams, their keys, and about 300 ledger rows, none of which can be deleted. The buckets in
# Redis expire by themselves within 6 minutes. REDIS_FAULT=1 empties that Redis, because it keeps nothing on disk.
set -u

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
GATEWAY="${GATEWAY:-http://127.0.0.1:8080}"
MOCK="${MOCK:-http://127.0.0.1:8090}"
CHAT="/v1/chat/completions"
EMBEDDINGS="/v1/embeddings"
TMP="$(mktemp -d)"
HEADERS="$TMP/headers"
BODY="$TMP/body"
fault=""

compose() { docker compose -f "$ROOT/deploy/compose.yaml" "$@"; }
restore() {
    [ "$fault" = paused ] && compose unpause redis >/dev/null 2>&1
    [ "$fault" = stopped ] && compose start redis >/dev/null 2>&1
    rm -rf "$TMP"
}
trap restore EXIT

# shellcheck source=tools/smoke/team-key.sh
. "$(dirname "$0")/team-key.sh"

failed=0
pass() { echo "PASS $1"; }
skip() { echo "SKIP $1: $2"; }
info() { echo "INFO $1: $2"; }
fail() {
    echo "FAIL $1: $2"
    failed=1
}
check() {
    local name=$1 actual=$2 expected=$3
    if [ "$actual" = "$expected" ]; then pass "$name"; else fail "$name" "expected '$expected', got '$actual'"; fi
}
# An integer in a range, ends included.
check_between() {
    local name=$1 actual=$2 low=$3 high=$4
    if [ "$actual" -ge "$low" ] 2>/dev/null && [ "$actual" -le "$high" ]; then pass "$name"; else
        fail "$name" "expected $low to $high, got '$actual'"
    fi
}

# Sets $STATUS and $TOOK (seconds) and fills $HEADERS and $BODY. Extra curl arguments follow the body.
post() {
    local path=$1 body=$2 timing
    shift 2
    timing=$(curl -sS -N --max-time 30 -o "$BODY" -D "$HEADERS" -w '%{http_code} %{time_total}' \
        -H "@$TEAM_KEY_HEADER" -H 'Content-Type: application/json' "$@" --data "$body" "$GATEWAY$path")
    STATUS=${timing%% *}
    TOOK=${timing##* }
}
header() { tr -d '\r' <"$HEADERS" | sed -n "s/^$1: *//Ip" | tail -1; }
limit_headers() { tr -d '\r' <"$HEADERS" | grep -ci '^x-ratelimit-'; }
chat_body() { printf '{"model":"mock-chat","messages":[{"role":"user","content":"%s"}]%s}' "${2:-Hi}" "${1:-}"; }
# The last number or string member $1 of the reply, streamed or not.
member() { grep -oE "\"$1\":\"?[^\",}]*" "$BODY" | tail -1 | sed 's/.*://; s/"//g'; }
scenario() {
    curl -fsS --max-time 5 -X PUT -H 'Content-Type: application/json' --data "$2" "$MOCK/__mock/scenarios/$1" \
        >/dev/null || fail "scenario $1" "the mock refused $2"
}
reset_mock() { curl -fsS --max-time 5 -X POST "$MOCK/__mock/reset" >/dev/null; }
mock_calls() { curl -fsS --max-time 10 "$MOCK/__mock/stats" | grep -oE '"lastSeq":[0-9]+' | cut -d: -f2; }

# PUTs the limits $1 (requests) and $2 (tokens) of $TEAM_ID on $GATEWAY; sets $STATUS and fills $BODY.
put_limits() {
    STATUS=$(curl -sS --max-time 10 -X PUT -o "$BODY" -w '%{http_code}' -H "@$ADMIN_HEADER" \
        -H 'Content-Type: application/json' --data "{\"requests_per_minute\":$1,\"tokens_per_minute\":$2}" \
        "$GATEWAY/admin/v1/teams/$TEAM_ID/limits")
}
# A new team with these limits: sets TEAM_ID and TEAM_KEY_HEADER, whose file no later team overwrites.
teams=0
new_team() {
    team_key_create
    teams=$((teams + 1))
    mv "$TEAM_KEY_HEADER" "$TMP/team-$teams-authorization"
    TEAM_KEY_HEADER="$TMP/team-$teams-authorization"
    put_limits "$1" "$2"
    [ "$STATUS" = 200 ] || fail "team limits $1 $2" "PUT gave $STATUS: $(cut -c1-300 "$BODY")"
}
redis() { compose exec -T redis redis-cli "$@" | tr -d '\r'; }
# Tokens in use in the bucket of $TEAM_ID, as a whole number; polls for up to 2 s, since a charge follows the reply.
tokens_in_redis() {
    local used=""
    for _ in $(seq 20); do
        used=$(redis HGET "llmgw:rl:{$TEAM_ID}" t)
        [ -n "$used" ] && [ "${used%%.*}" -gt 0 ] 2>/dev/null && break
        sleep 0.1
    done
    printf '%.0f' "${used:-0}"
}
median_ms() { sort -n | awk '{ v[NR] = $1 } END { printf "%.2f", v[int((NR + 1) / 2)] * 1000 }'; }
median_of_chats() {
    for _ in $(seq "$1"); do
        post "$CHAT" "$(chat_body)"
        echo "$TOOK"
    done | median_ms
}

reset_mock || {
    echo "FAIL preflight: the mock does not answer at $MOCK"
    exit 1
}
curl -fsS --max-time 5 "$GATEWAY/actuator/health" >/dev/null || {
    echo "FAIL preflight: the gateway does not answer at $GATEWAY"
    exit 1
}
[ "$(redis PING)" = PONG ] || {
    echo "FAIL preflight: compose Redis does not answer"
    exit 1
}
log_start=0
[ -n "${GATEWAY_LOG:-}" ] && log_start=$(wc -l <"$GATEWAY_LOG")

# 1. Five requests a minute.
new_team 5 null
first_team=$TEAM_ID
first_key=$TEAM_KEY_HEADER
remaining=""
for _ in $(seq 5); do
    post "$CHAT" "$(chat_body)"
    [ "$STATUS" = 200 ] || fail "1 call within the limit" "$STATUS"
    remaining="$remaining$(header x-ratelimit-remaining-requests) "
done
check "1 remaining" "$remaining" "4 3 2 1 0 "
post "$CHAT" "$(chat_body)"
check "1 sixth call" "$STATUS" 429
check "1 row" "$(cat "$BODY")" \
    '{"error":{"message":"Your team reached its limit of requests per minute; retry later.","type":"requests","param":null,"code":"rate_limit_exceeded"}}'
retry_after=$(header retry-after)
check_between "1 retry-after" "$retry_after" 1 12
check_between "1 retry-after-ms" "$(header retry-after-ms)" 1 12000
check "1 limit" "$(header x-ratelimit-limit-requests)" 5
if header x-ratelimit-reset-requests | grep -qE '^([1-5]?[0-9]s|1m0s)$'; then pass "1 reset"; else
    fail "1 reset" "$(header x-ratelimit-reset-requests)"
fi

# 2. Other teams, while the first is refused.
new_team 5 null
post "$CHAT" "$(chat_body)"
check "2 a second team" "$STATUS" 200
new_team null null
post "$CHAT" "$(chat_body)"
check "2 a team with no limit" "$STATUS" 200
check "2 its limit headers" "$(limit_headers)" 0

# 4 and 5 come before 3, which waits until the first team is let in again.
TEAM_ID=$first_team
TEAM_KEY_HEADER=$first_key
team_key_add second
TEAM_KEY_HEADER=$NEW_KEY_HEADER
post "$CHAT" "$(chat_body)"
check "4 a second key of the team" "$STATUS" 429
TEAM_KEY_HEADER=$first_key
before=$(mock_calls)
post "$CHAT" "not json"
check "5 an invalid body" "$STATUS" 429
check "5 the mock saw nothing" "$(mock_calls)" "$before"

# 3. After retry-after, and no earlier than the last refusal said.
sleep "$(header retry-after)"
post "$CHAT" "$(chat_body)"
check "3 after retry-after" "$STATUS" 200

# 6. Tokens: a call past the limit passes and the next is refused.
scenario mock-chat '{"otherwise":{"usage":{"promptTokens":100,"completionTokens":40}}}'
new_team null 100
post "$CHAT" "$(chat_body)"
check "6 the call past the limit" "$STATUS" 200
check "6 remaining before it" "$(header x-ratelimit-remaining-tokens)" 100
total=$(member total_tokens)
sleep 0.2
post "$CHAT" "$(chat_body)"
check "6 the next call" "$STATUS" 429
check "6 type" "$(member type)" tokens
check "6 code" "$(member code)" rate_limit_exceeded
check "6 remaining" "$(header x-ratelimit-remaining-tokens)" 0
# A refusal takes nothing, so the bucket still holds the charge as it was made.
check_between "6 tokens in Redis against total_tokens" "$(tokens_in_redis)" "$((total - 1))" "$total"

# 7. The same for a stream, a stream the client cuts, and an embedding.
new_team null 1000000
post "$CHAT" "$(chat_body ',"stream":true,"stream_options":{"include_usage":true}')"
check "7 stream status" "$STATUS" 200
check "7 stream headers" "$(limit_headers)" 3
total=$(member total_tokens)
check "7 stream tokens in Redis" "$(tokens_in_redis)" "$total"
new_team null 1000000
post "$EMBEDDINGS" '{"model":"mock-embed","input":"Hi there","dimensions":4}'
check "7 embedding status" "$STATUS" 200
check "7 embedding headers" "$(limit_headers)" 3
total=$(member total_tokens)
check "7 embedding tokens in Redis" "$(tokens_in_redis)" "$total"
new_team null 1000000
scenario mock-chat "{\"otherwise\":{\"latency\":{\"perTokenMs\":100},\"content\":{\"mode\":\"fixed\",\"text\":\"$(printf 'word %.0s' {1..50})\"}}}"
curl -sS -N --max-time 1 -D "$HEADERS" -o "$BODY" -H "@$TEAM_KEY_HEADER" -H 'Content-Type: application/json' \
    --data "$(chat_body ',"stream":true')" "$GATEWAY$CHAT" 2>/dev/null
check "7 cut stream headers" "$(limit_headers)" 3
check_between "7 cut stream tokens in Redis" "$(tokens_in_redis)" 1 1000

# 8. The overshoot, informational: all are admitted, because none has ended when the last one starts.
scenario mock-chat '{"otherwise":{"latency":{"ttftMs":1500},"usage":{"promptTokens":100,"completionTokens":40}}}'
new_team null 100
seq 30 | xargs -P 30 -I{} curl -sS --max-time 30 -o /dev/null -w '%{http_code}\n' -H "@$TEAM_KEY_HEADER" \
    -H 'Content-Type: application/json' --data "$(chat_body)" "$GATEWAY$CHAT" >"$TMP/burst"
answered=$(grep -c '^200$' "$TMP/burst")
info "8 overshoot" "$answered of 30 concurrent calls answered: $((answered * 140)) tokens on a limit of 100 a minute"
post "$CHAT" "$(chat_body)"
check "8 a call after the burst" "$STATUS" 429
reset_mock

# 9. A provider's 429 beside our headers.
new_team 100 null
scenario mock-chat '{"otherwise":{"error":{"status":429}}}'
post "$CHAT" "$(chat_body)"
check "9 status" "$STATUS" 429
check "9 code" "$(member code)" upstream_rate_limited
check "9 remaining" "$(header x-ratelimit-remaining-requests)" 99
reset_mock

# 10. A raised limit, and a bad one.
new_team 1 null
post "$CHAT" "$(chat_body)"
post "$CHAT" "$(chat_body)"
check "10 refused before" "$STATUS" 429
put_limits 10 null
check "10 PUT" "$STATUS" 200
post "$CHAT" "$(chat_body)"
check "10 the next call" "$STATUS" 200
put_limits 0 null
check "10 a bad value" "$STATUS $(member param)" "400 requests_per_minute"

# 11. One limit over two gateways.
if [ -n "${GATEWAY2:-}" ]; then
    new_team 20 null
    # Its refresh interval is 30 s by default, and this team's first call there must already be limited.
    for _ in $(seq 40); do
        settled=$(curl -sS --max-time 10 -o /dev/null -D - -H "@$TEAM_KEY_HEADER" "$GATEWAY2/v1/smoke-unknown" |
            grep -ci '^x-ratelimit-limit-requests')
        [ "$settled" = 1 ] && break
        sleep 1
    done
    check "11 the second gateway has the limit" "$settled" 1
    # Those polls counted against it, so the bucket starts again.
    redis DEL "llmgw:rl:{$TEAM_ID}" >/dev/null
    for i in $(seq 40); do
        if [ $((i % 2)) = 0 ]; then echo "$GATEWAY"; else echo "$GATEWAY2"; fi
    done | xargs -P 8 -I{} curl -sS --max-time 30 -o /dev/null -w '%{http_code}\n' -H "@$TEAM_KEY_HEADER" \
        -H 'Content-Type: application/json' --data "$(chat_body)" "{}$CHAT" >"$TMP/split"
    check_between "11 answered of 40" "$(grep -c '^200$' "$TMP/split")" 20 21
    check "11 the rest refused" "$(grep -cvE '^(200|429)$' "$TMP/split")" 0
else
    skip "11 two gateways" "set GATEWAY2"
fi

# 12. Redis stopped, started, hung and back. All of it is inside the minute of the first WARN.
if [ "${REDIS_FAULT:-}" = 1 ]; then
    # Polls until a call of the limited team carries limit headers; prints how long it took.
    until_limited() {
        local from now
        from=$(date +%s%3N)
        for _ in $(seq 100); do
            post "$CHAT" "$(chat_body)"
            [ "$(limit_headers)" -gt 0 ] && break
            sleep 0.05
        done
        now=$(date +%s%3N)
        echo $((now - from))
    }
    # $1 name, $2 calls, $3 the most a call may take, in seconds.
    unlimited_calls() {
        local bad=0 slow=0
        for _ in $(seq "$2"); do
            post "$CHAT" "$(chat_body)"
            [ "$STATUS" = 200 ] && [ "$(limit_headers)" = 0 ] || bad=$((bad + 1))
            awk -v t="$TOOK" -v most="$3" 'BEGIN { exit !(t > most) }' && slow=$((slow + 1))
        done
        check "12 $1: calls not a plain 200" "$bad" 0
        check "12 $1: calls over $3 s" "$slow" 0
    }
    fault_log=0
    [ -n "${GATEWAY_LOG:-}" ] && fault_log=$(wc -l <"$GATEWAY_LOG")
    new_team 1000 null
    usual=$(median_of_chats 20)
    info "12 usual time" "$usual ms (median of 20)"
    # Room for one slow call beside the median.
    most=$(awk -v usual="$usual" 'BEGIN { printf "%.3f", usual / 1000 + 0.05 }')
    if compose stop -t 1 redis >/dev/null 2>&1; then
        fault=stopped
        sleep 0.2
        unlimited_calls stopped 50 "$most"
        compose start redis >/dev/null 2>&1 && fault=""
        check_between "12 limited again after a start, ms" "$(until_limited)" 0 2000
        compose pause redis >/dev/null 2>&1 && fault=paused
        unlimited_calls hung 10 "$(awk -v most="$most" 'BEGIN { printf "%.3f", most + 0.1 }')"
        # After 5 s with no answer the next timeout drops the connection, and calls no longer wait (SilenceWatch).
        sleep 5
        post "$CHAT" "$(chat_body)"
        unlimited_calls "hung for over 5 s" 20 "$most"
        compose unpause redis >/dev/null 2>&1 && fault=""
        check_between "12 limited again after a hang, ms" "$(until_limited)" 0 2000
        check "12 Redis left running" "$(redis PING)" PONG
        if [ -n "${GATEWAY_LOG:-}" ]; then
            sleep 0.5
            tail -n "+$((fault_log + 1))" "$GATEWAY_LOG" >"$TMP/log"
            check "12 one WARN" "$(grep -c 'Rate limits not enforced' "$TMP/log")" 1
            check "12 one INFO" "$(grep -c 'Rate limits enforced again' "$TMP/log")" 1
            check "12 no ERROR" "$(grep -c ' ERROR ' "$TMP/log")" 0
        else
            skip "12 log" "set GATEWAY_LOG"
        fi
    else
        fail "12 Redis stopped" "docker compose stop redis failed"
    fi
else
    skip "12 Redis stopped and hung" "set REDIS_FAULT=1"
fi

# 13. No text, key or address in the log. The needles are read from a mode-600 file, so no key is in argv.
if [ -n "${GATEWAY_LOG:-}" ]; then
    canary="canary$$x$RANDOM"
    new_team 1 1
    post "$CHAT" "$(chat_body '' "$canary")"
    post "$CHAT" "$(chat_body '' "$canary")"
    check "13 the second call is refused" "$STATUS" 429
    sleep 0.5
    tail -n "+$((log_start + 1))" "$GATEWAY_LOG" >"$TMP/log"
    (
        umask 077
        sed 's/^Authorization: Bearer //' "$TMP"/*authorization >"$TMP/needles"
        printf '%s\n' "$canary" 'redis://' ":${LLMGW_REDIS_PORT:-6390}" >>"$TMP/needles"
    )
    if [ ! -s "$TMP/log" ]; then
        fail "13 log" "nothing to read"
    else
        check "13 lines with a key, a prompt or the address" "$(grep -cFf "$TMP/needles" "$TMP/log")" 0
    fi
else
    skip "13 log" "set GATEWAY_LOG"
fi

# 14. Latency, informational: compare with the last baseline in docs/knowledge/runs/.
reset_mock
new_team null null
plain=$(median_of_chats 100)
new_team 1000000 1000000000
limited=$(median_of_chats 100)
info "14 chat through the gateway" "$plain ms with no limit, $limited ms with both (medians of 100)"
skip "14 the existing scripts" \
    "run chat-completions.sh, streaming.sh, anthropic.sh, embeddings.sh, prices.sh, auth.sh and ledger.sh"

reset_mock
exit "$failed"
