#!/usr/bin/env bash
# Exercises the exact response cache over real HTTP (CACHE-01 section 8, the gateway-smoke skill).
# Needs gateway-app (profile `local`), mock-provider and compose Postgres and Redis already running; it never starts or
# stops either app, and it resets the mock. It calls no real provider.
# Usage, from anywhere: bash tools/smoke/cache.sh
# Optional environment:
#   GATEWAY, MOCK   base URLs, default http://127.0.0.1:8080 and http://127.0.0.1:8090
#   GATEWAY2        a second gateway on the same Postgres and Redis; turns on scenario 15
#   GATEWAY_LOG     the gateway's log file; turns on scenario 18 and the log halves of scenarios 13 and 17
#   REDIS_FAULT=1   runs scenario 17: stops, starts, pauses and unpauses compose Redis, then leaves it running
#   SMOKE_ADMIN_KEY the admin key, default the `local` profile's fake
# Prints "PASS <check>", "SKIP <check>: <why>", "INFO <check>: <value>" or "FAIL <check>: <evidence>" per check, runs
# every check and exits 1 if any failed. It takes about a minute, with GATEWAY2 up to 40 s more.
# Whether the provider was called is read from the mock's counter, because the mock answers equal requests equally: run
# nothing else against that mock meanwhile.
# Each run leaves about 20 teams, their keys, and 250 to 350 ledger rows, none of which can be deleted. Its cache entries
# expire by themselves within 10 minutes. REDIS_FAULT=1 empties that Redis, because it keeps nothing on disk.
# With GATEWAY_LOG, leave a minute between two runs on one gateway: scenario 13's WARN comes at most once a minute.
set -u

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
GATEWAY="${GATEWAY:-http://127.0.0.1:8080}"
MOCK="${MOCK:-http://127.0.0.1:8090}"
CHAT="/v1/chat/completions"
CANARY="canary$$x$RANDOM"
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

redis() { compose exec -T redis redis-cli --raw "$@" | tr -d '\r'; }
sql() { compose exec -T postgres psql -U llmgw -d llmgw -At -c "$1"; }
mock_calls() { curl -fsS --max-time 10 "$MOCK/__mock/stats" | grep -oE '"lastSeq":[0-9]+' | cut -d: -f2; }
scenario() {
    curl -fsS --max-time 5 -X PUT -H 'Content-Type: application/json' --data "$2" "$MOCK/__mock/scenarios/$1" \
        >/dev/null || fail "scenario $1" "the mock refused $2"
}
answers() { scenario "${2:-mock-chat}" "{\"otherwise\":{\"content\":{\"mode\":\"fixed\",\"text\":\"$1\"}}}"; }
reset_mock() { curl -fsS --max-time 5 -X POST "$MOCK/__mock/reset" >/dev/null; }

# Sets $STATUS and $TOOK (seconds) and fills $HEADERS and $BODY. Extra curl arguments follow the body.
to=$GATEWAY
chat() {
    local body=$1 timing
    shift
    timing=$(curl -sS -N --max-time 30 -o "$BODY" -D "$HEADERS" -w '%{http_code} %{time_total}' \
        -H "@$TEAM_KEY_HEADER" -H 'Content-Type: application/json' "$@" --data "$body" "$to$CHAT")
    STATUS=${timing%% *}
    TOOK=${timing##* }
}
header() { tr -d '\r' <"$HEADERS" | sed -n "s/^$1: *//Ip" | tail -1; }
# A chat, then "<status> <x-gateway-cache or ->, <provider calls>" against $2.
expect() {
    local name=$1 expected=$2 before status
    shift 2
    before=$(mock_calls)
    chat "$@"
    status=$(header x-gateway-cache)
    check "$name" "$STATUS ${status:--}, $(($(mock_calls) - before))" "$expected"
}
# A request whose text is $1; $2 are more members, each with a comma before it.
request() { printf '{"model":"mock-chat","messages":[{"role":"user","content":"%s"}]%s}' "$CANARY $1" "${2:-}"; }

# PUTs the lifetime $1 of $TEAM_ID; sets $STATUS and fills $BODY.
put_cache() {
    STATUS=$(curl -sS --max-time 10 -X PUT -o "$BODY" -w '%{http_code}' -H "@$ADMIN_HEADER" \
        -H 'Content-Type: application/json' --data "{\"ttl_seconds\":$1}" "$GATEWAY/admin/v1/teams/$TEAM_ID/cache")
}
delete_entries() {
    STATUS=$(curl -sS --max-time 40 -X DELETE -o "$BODY" -w '%{http_code}' -H "@$ADMIN_HEADER" \
        "$GATEWAY/admin/v1/teams/$TEAM_ID/cache/entries")
}
# A new team with this lifetime: sets TEAM_ID and TEAM_KEY_HEADER, whose file no later team overwrites.
teams=0
new_team() {
    team_key_create
    teams=$((teams + 1))
    mv "$TEAM_KEY_HEADER" "$TMP/team-$teams-authorization"
    TEAM_KEY_HEADER="$TMP/team-$teams-authorization"
    put_cache "$1"
    [ "$STATUS" = 200 ] || fail "team cache $1" "PUT gave $STATUS: $(cut -c1-300 "$BODY")"
}
entries() { redis KEYS "llmgw:cache:*:{$TEAM_ID}:*"; }
count_entries() { entries | grep -c .; }
# A write follows its reply: polls for up to 2 s until the team has $1 entries.
await_entries() {
    for _ in $(seq 40); do
        [ "$(count_entries)" = "$1" ] && return
        sleep 0.05
    done
    fail "a team's entries" "expected $1, got $(count_entries)"
}
median_ms() { sort -n | awk '{ v[NR] = $1 } END { printf "%.2f", v[int((NR + 1) / 2)] * 1000 }'; }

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

# 1. Off, which a new team is.
new_team null
expect "1 off, first" "200 -, 1" "$(request one)"
expect "1 off, second" "200 -, 1" "$(request one)"
check "1 no key in Redis" "$(count_entries)" 0

# 2 and 3. On: a miss, a hit, and what a hit uses.
new_team 60
curl -sS --max-time 10 -X PUT -o /dev/null -H "@$ADMIN_HEADER" -H 'Content-Type: application/json' \
    --data '{"requests_per_minute":100,"tokens_per_minute":100000}' "$GATEWAY/admin/v1/teams/$TEAM_ID/limits"
expect "2 first" "200 miss, 1" "$(request two)"
cp "$BODY" "$TMP/first"
first_id=$(header x-request-id)
check "2 no age on a miss" "$(header age)" ""
await_entries 1
expect "2 second" "200 hit, 0" "$(request two)"
if cmp -s "$TMP/first" "$BODY"; then pass "2 equal bodies"; else fail "2 equal bodies" "they differ"; fi
check_between "2 age" "$(header age)" 0 5
hit_id=$(header x-request-id)
if [ -n "$hit_id" ] && [ "$hit_id" != "$first_id" ]; then pass "2 a new request ID"; else
    fail "2 a new request ID" "'$first_id' then '$hit_id'"
fi
check "3 cost" "$(header x-gateway-cost-usd)" 0
requests=$(header x-ratelimit-remaining-requests)
tokens=$(header x-ratelimit-remaining-tokens)
chat "$(request two)"
check_between "3 requests left, one lower" "$((requests - $(header x-ratelimit-remaining-requests)))" 0 1
check_between "3 tokens left, none taken" "$(header x-ratelimit-remaining-tokens)" "$tokens" 100000
for _ in $(seq 20); do
    rows=$(sql "SELECT count(*) FROM usage_ledger WHERE request_id = '$first_id'")
    [ "$rows" = 1 ] && break
    sleep 0.2
done
check "3 the miss has a ledger row" "$rows" 1
check "3 the hit has none" "$(sql "SELECT count(*) FROM usage_ledger WHERE request_id = '$hit_id'")" 0

# 4. The same request, written another way.
new_team 60
tool() {
    printf ',"tools":[{"type":"function","function":{"name":"f","description":"%s","parameters":{"type":"object","properties":{%s}}}}]' \
        "$1" "$2"
}
ab='"a":{"type":"string"},"b":{"type":"string"}'
ba='"b":{"type":"string"},"a":{"type":"string"}'
chat "$(request four ",\"temperature\":0.5,\"seed\":1,\"user\":\"u1\",\"metadata\":{\"call\":\"1\"}$(tool d "$ab")")"
await_entries 1
expect "4 members in another order" "200 hit, 0" \
    "{\"seed\":1,\"temperature\":0.5$(tool d "$ab"),\"messages\":[{\"content\":\"$CANARY four\",\"role\":\"user\"}],\"model\":\"mock-chat\"}"
expect "4 other metadata and user" "200 hit, 0" \
    "$(request four ",\"temperature\":0.5,\"seed\":1,\"user\":\"u2\",\"metadata\":{\"call\":\"2\"}$(tool d "$ab")")"

# 5. One change each.
expect "5 temperature" "200 miss, 1" "$(request four ",\"temperature\":0.6,\"seed\":1$(tool d "$ab")")"
expect "5 seed" "200 miss, 1" "$(request four ",\"temperature\":0.5,\"seed\":2$(tool d "$ab")")"
expect "5 a tool's description" "200 miss, 1" "$(request four ",\"temperature\":0.5,\"seed\":1$(tool e "$ab")")"
expect "5 the order of schema properties" "200 miss, 1" \
    "$(request four ",\"temperature\":0.5,\"seed\":1$(tool d "$ba")")"
expect "5 an unknown member" "200 miss, 1" "$(request four ",\"temperature\":0.5,\"seed\":1,\"x_new\":1$(tool d "$ab")")"

# 6. Another team.
new_team 60
expect "6 one team" "200 miss, 1" "$(request six)"
await_entries 1
expect "6 the same team" "200 hit, 0" "$(request six)"
new_team 60
expect "6 another team" "200 miss, 1" "$(request six)"

# 7. no-cache refreshes.
new_team 60
answers old
chat "$(request seven)"
await_entries 1
answers new
expect "7 no-cache" "200 bypass, 1" "$(request seven)" -H 'cache-control: no-cache'
check "7 its answer" "$(grep -c '"new"' "$BODY")" 1
for _ in $(seq 20); do
    chat "$(request seven)"
    grep -q '"new"' "$BODY" && break
    sleep 0.05
done
check "7 then" "$(header x-gateway-cache) $(grep -c '"new"' "$BODY")" "hit 1"

# 8. no-store, and both.
new_team 60
answers stored
expect "8 no-store" "200 miss, 1" "$(request eight)" -H 'cache-control: no-store'
sleep 0.3
expect "8 again" "200 miss, 1" "$(request eight)"
await_entries 1
answers later
expect "8 both" "200 bypass, 1" "$(request eight)" -H 'cache-control: no-cache, no-store'
sleep 0.3
expect "8 the stored one" "200 hit, 0" "$(request eight)"
check "8 its answer" "$(grep -c '"stored"' "$BODY")" 1

# 9. Ages and lifetimes.
new_team 60
chat "$(request nine)"
await_entries 1
sleep 2.1
expect "9 max-age=60 after 2 s" "200 hit, 0" "$(request nine)" -H 'cache-control: max-age=60'
expect "9 max-age=1 after 2 s" "200 miss, 1" "$(request nine)" -H 'cache-control: max-age=1'
new_team 60
chat "$(request nine)" -H 'x-gateway-cache-ttl: 1'
sleep 2.1
expect "9 a lifetime of 1 s after 2 s" "200 miss, 1" "$(request nine)"
expect "9 a lifetime of 0" "400 -, 0" "$(request nine)" -H 'x-gateway-cache-ttl: 0'

# 10. What is not stored.
new_team 60
# Scenario 8 left a one-word answer, which max_tokens 1 does not cut.
reset_mock
expect "10 length" "200 miss, 1" "$(request length ',"max_tokens":1')"
check "10 it was cut" "$(grep -c '"finish_reason":"length"' "$BODY")" 1
scenario mock-chat '{"otherwise":{"content":{"mode":"fixed","text":"x","finish":"refusal"}}}'
expect "10 content_filter" "200 miss, 1" "$(request filter)"
check "10 it was filtered" "$(grep -c '"finish_reason":"content_filter"' "$BODY")" 1
scenario mock-chat '{"otherwise":{"usage":{"omit":true}}}'
expect "10 no usage" "200 miss, 1" "$(request usage)"
check "10 it was estimated" "$(header x-gateway-usage-estimated)" true
scenario mock-chat '{"otherwise":{"error":{"status":429}}}'
expect "10 a provider's 429" "429 -, 1" "$(request error)"
reset_mock
# The writer keeps order, so once a later answer is stored, one that is absent never comes.
chat "$(request marker)"
await_entries 1

# 11. Web search, and a stream.
new_team 60
expect "11 web search" "200 bypass, 1" "$(request eleven ',"web_search_options":{}')"
expect "11 web search again" "200 bypass, 1" "$(request eleven ',"web_search_options":{}')"
expect "11 a stream" "200 -, 1" "$(request eleven ',"stream":true')"
expect "11 a stream again" "200 -, 1" "$(request eleven ',"stream":true')"
check "11 nothing stored" "$(count_entries)" 0

# 12. The Anthropic path.
claude=$(request twelve | sed 's/mock-chat/mock-claude/')
expect "12 first" "200 miss, 1" "$claude"
cp "$BODY" "$TMP/first"
await_entries 1
expect "12 second" "200 hit, 0" "$claude"
if cmp -s "$TMP/first" "$BODY"; then pass "12 equal bodies"; else fail "12 equal bodies" "they differ"; fi
check "12 deployment" "$(header x-gateway-deployment)" anthropic

# 13. A corrupted entry.
new_team 60
chat "$(request thirteen)"
await_entries 1
corrupt_log=0
[ -n "${GATEWAY_LOG:-}" ] && corrupt_log=$(wc -l <"$GATEWAY_LOG")
redis SETRANGE "$(entries)" 0 '!!!!' >/dev/null
expect "13 corrupted" "200 miss, 1" "$(request thirteen)"
sleep 0.3
expect "13 written again" "200 hit, 0" "$(request thirteen)"
if [ -n "${GATEWAY_LOG:-}" ]; then
    sleep 0.5
    check "13 one WARN" \
        "$(tail -n "+$((corrupt_log + 1))" "$GATEWAY_LOG" | grep -c 'Unreadable cache entries: count=')" 1
else
    skip "13 log" "set GATEWAY_LOG"
fi

# 14. Deleting one team's entries.
new_team 600
chat "$(request fourteen)"
await_entries 1
kept_team=$TEAM_ID
kept_key=$TEAM_KEY_HEADER
new_team 600
chat "$(request fourteen)"
chat "$(request 'fourteen b')"
await_entries 2
delete_entries
check "14 deleted" "$STATUS $(cat "$BODY")" '200 {"deleted":2}'
expect "14 then" "200 miss, 1" "$(request fourteen)"
put_cache null
check "14 PUT null" "$STATUS $(grep -c '"response_cache":null' "$BODY")" "200 1"
expect "14 off" "200 -, 1" "$(request fourteen)"
TEAM_ID=$kept_team
TEAM_KEY_HEADER=$kept_key
expect "14 the other team" "200 hit, 0" "$(request fourteen)"

# 15. Two gateways on one Redis.
if [ -n "${GATEWAY2:-}" ]; then
    new_team 600
    answers "through the first"
    chat "$(request fifteen)"
    await_entries 1
    # From here a call to the provider would bring another answer.
    answers "from the provider"
    to=$GATEWAY2
    # Its refresh interval is 30 s by default.
    for _ in $(seq 40); do
        chat "$(request poll)"
        [ -n "$(header x-gateway-cache)" ] && break
        sleep 1
    done
    expect "15 the second gateway" "200 hit, 0" "$(request fifteen)"
    check "15 the first one's answer" "$(grep -c 'through the first' "$BODY")" 1
    to=$GATEWAY
    reset_mock
else
    skip "15 two gateways" "set GATEWAY2"
fi

# 16. How Redis runs.
check "16 maxmemory-policy" "$(redis CONFIG GET maxmemory-policy | tail -1)" allkeys-lru
check "16 maxmemory" "$(redis CONFIG GET maxmemory | tail -1)" $((384 * 1024 * 1024))

# 17. Redis stopped, started, hung and back. All of it is inside the minute of the first WARN.
if [ "${REDIS_FAULT:-}" = 1 ]; then
    # Polls until the stored chat is a hit; prints how long it took, in ms.
    until_hit() {
        local from
        from=$(date +%s%3N)
        for _ in $(seq 100); do
            chat "$(request seventeen)"
            [ "$(header x-gateway-cache)" = hit ] && break
            sleep 0.05
        done
        echo $(($(date +%s%3N) - from))
    }
    # $1 name, $2 calls, $3 the most a call may take, in seconds.
    misses() {
        local bad=0 slow=0
        for _ in $(seq "$2"); do
            chat "$(request seventeen)"
            [ "$STATUS $(header x-gateway-cache)" = "200 miss" ] || bad=$((bad + 1))
            awk -v t="$TOOK" -v most="$3" 'BEGIN { exit !(t > most) }' && slow=$((slow + 1))
        done
        check "17 $1: calls not a plain miss" "$bad" 0
        check "17 $1: calls over $3 s" "$slow" 0
    }
    fault_log=0
    [ -n "${GATEWAY_LOG:-}" ] && fault_log=$(wc -l <"$GATEWAY_LOG")
    new_team 600
    usual=$(for i in $(seq 20); do
        chat "$(request "usual $i")"
        echo "$TOOK"
    done | median_ms)
    info "17 usual time of a miss" "$usual ms (median of 20)"
    # Room for one slow call beside the median.
    most=$(awk -v usual="$usual" 'BEGIN { printf "%.3f", usual / 1000 + 0.05 }')
    chat "$(request seventeen)"
    if compose stop -t 1 redis >/dev/null 2>&1; then
        fault=stopped
        sleep 0.2
        misses stopped 50 "$most"
        compose start redis >/dev/null 2>&1 && fault=""
        check_between "17 a hit again after a start, ms" "$(until_hit)" 0 3000
        compose pause redis >/dev/null 2>&1 && fault=paused
        misses hung 10 "$(awk -v usual="$usual" 'BEGIN { printf "%.3f", usual / 1000 + 0.15 }')"
        compose unpause redis >/dev/null 2>&1 && fault=""
        check_between "17 a hit again after a hang, ms" "$(until_hit)" 0 3000
        check "17 Redis left running" "$(redis PING)" PONG
        if [ -n "${GATEWAY_LOG:-}" ]; then
            sleep 0.5
            tail -n "+$((fault_log + 1))" "$GATEWAY_LOG" >"$TMP/log"
            check "17 one WARN" "$(grep -c 'Response cache not answering' "$TMP/log")" 1
            check "17 one INFO" "$(grep -c 'Response cache answering again' "$TMP/log")" 1
            check "17 no ERROR" "$(grep -c ' ERROR ' "$TMP/log")" 0
        else
            skip "17 log" "set GATEWAY_LOG"
        fi
    else
        fail "17 Redis stopped" "docker compose stop redis failed"
    fi
else
    skip "17 Redis stopped and hung" "set REDIS_FAULT=1"
fi

# 18. No text of a prompt in a key name, an entry or the log. The mock never echoes one by default.
new_team 60
chat "$(request eighteen)"
await_entries 1
check "18 key names with the prompt" "$(redis KEYS 'llmgw:*' | grep -c "$CANARY")" 0
value=$(redis GET "$(entries)")
check "18 the entry holds the reply" "$(printf '%s' "$value" | grep -c '"completion"')" 1
check "18 and not the prompt" "$(printf '%s' "$value" | grep -c "$CANARY")" 0
if [ -n "${GATEWAY_LOG:-}" ]; then
    sleep 0.5
    tail -n "+$((log_start + 1))" "$GATEWAY_LOG" >"$TMP/log"
    if [ ! -s "$TMP/log" ]; then fail "18 log" "nothing to read"; else
        # The needles are read from a mode-600 file, so no key is in argv.
        (
            umask 077
            sed 's/^Authorization: Bearer //' "$TMP"/*authorization >"$TMP/needles"
            printf '%s\n' "$CANARY" 'redis://' >>"$TMP/needles"
        )
        check "18 log lines with a key, a prompt or the address" "$(grep -cFf "$TMP/needles" "$TMP/log")" 0
    fi
else
    skip "18 log" "set GATEWAY_LOG"
fi

# 19. Latency, informational: compare with the last baseline in docs/knowledge/runs/.
reset_mock
# $1: the same text each time, or empty for another one each time.
median_of_chats() {
    for i in $(seq 100); do
        chat "$(request "${1:-latency $i}")"
        echo "$TOOK"
    done | median_ms
}
new_team null
off=$(median_of_chats)
new_team 60
miss=$(median_of_chats)
chat "$(request same)"
sleep 0.5
hit=$(median_of_chats same)
check "19 the last one was a hit" "$(header x-gateway-cache)" hit
info "19 chat through the gateway" "$off ms with the cache off, $miss ms a miss, $hit ms a hit (medians of 100)"
skip "19 the existing scripts" \
    "run chat-completions.sh, streaming.sh, anthropic.sh, embeddings.sh, prices.sh, auth.sh, ledger.sh and ratelimit.sh"

reset_mock
exit "$failed"
