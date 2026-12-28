#!/usr/bin/env bash
# Exercises the per-call cost and the usage ledger over real HTTP (COST-02 section 8, the gateway-smoke skill).
# Needs gateway-app (profile `local`), mock-provider and compose Postgres already running; it never starts or stops
# either app, and it resets the mock. It calls no real provider, and every price it enters is invented.
# Usage, from anywhere: bash tools/smoke/ledger.sh
# Optional environment:
#   GATEWAY, MOCK   base URLs, default http://127.0.0.1:8080 and http://127.0.0.1:8090
#   GATEWAY_LOG     the gateway's log file; turns on the log halves of scenarios 10 and 11
#   PG_FAULT=1      runs scenario 10: pauses compose Postgres for 5 s, then restores the stack as found
#   SMOKE_ADMIN_KEY the admin key, default the `local` profile's fake
# Prints "PASS <check>", "SKIP <check>: <why>", "INFO <check>: <value>" or "FAIL <check>: <evidence>" per check, runs
# every check and exits 1 if any failed. It reads the ledger with psql in the compose container, SELECT only. Each run
# leaves one team, its key, one price per mock model and about 280 ledger rows, none of which can be deleted.
# Scenarios 12 and 13 stop the gateway, so they stay manual.
set -u

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
GATEWAY="${GATEWAY:-http://127.0.0.1:8080}"
MOCK="${MOCK:-http://127.0.0.1:8090}"
CHAT="/v1/chat/completions"
EMBEDDINGS="/v1/embeddings"
RUN="$(date +%s)-$$"
UUID='^[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$'
TMP="$(mktemp -d)"
HEADERS="$TMP/headers"
BODY="$TMP/body"
paused=""

restore() {
    [ -n "$paused" ] && docker compose -f "$ROOT/deploy/compose.yaml" unpause postgres >/dev/null
    rm -rf "$TMP"
}
trap restore EXIT

# shellcheck source=tools/smoke/team-key.sh
. "$(dirname "$0")/team-key.sh"
# shellcheck source=tools/smoke/seed-prices.sh
. "$(dirname "$0")/seed-prices.sh"

failed=0
pass() { echo "PASS $1"; }
skip() { echo "SKIP $1: $2"; }
fail() {
    echo "FAIL $1: $2"
    failed=1
}
check() {
    local name=$1 actual=$2 expected=$3
    if [ "$actual" = "$expected" ]; then pass "$name"; else fail "$name" "expected '$expected', got '$actual'"; fi
}
# Two computed values: both empty proves nothing.
check_same() {
    local name=$1 actual=$2 expected=$3
    if [ -z "$actual" ]; then fail "$name" "nothing to compare"; else check "$name" "$actual" "$expected"; fi
}
check_lacks() {
    local name=$1 file=$2 needle=$3
    if [ ! -s "$file" ]; then
        fail "$name" "nothing to read"
    elif grep -qF -- "$needle" "$file"; then
        fail "$name" "'$needle' found"
    else
        pass "$name"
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
chat_body() { printf '{"model":"%s","messages":[{"role":"user","content":"%s"}]%s}' "$1" "${3:-Hi}" "${2:-}"; }
ASKING=',"stream":true,"stream_options":{"include_usage":true}'
# The last number or string member $1 of the reply, streamed or not.
member() { grep -oE "\"$1\":\"?[^\",}]*" "$BODY" | tail -1 | sed 's/.*://; s/"//g'; }
scenario() {
    curl -fsS --max-time 5 -X PUT -H 'Content-Type: application/json' --data "$2" "$MOCK/__mock/scenarios/$1" \
        >/dev/null || fail "scenario $1" "the mock refused $2"
}
reset_mock() { curl -fsS --max-time 5 -X POST "$MOCK/__mock/reset" >/dev/null; }

sql() { docker compose -f "$ROOT/deploy/compose.yaml" exec -T postgres psql -U llmgw -d llmgw -At -c "$1"; }
COLUMNS_READ="operation, outcome, team_id, model, input_tokens, output_tokens, usage_estimated, cost, unpriced_reason"
# Sets $ROW to the ledger rows of request $1, `|` between columns; polls for up to 5 s. Empty when there is none.
row() {
    ROW=""
    if ! echo "$1" | grep -qE "$UUID"; then
        fail "request ID" "'$1' is not one"
        return
    fi
    for _ in $(seq 20); do
        ROW=$(sql "SELECT $COLUMNS_READ FROM usage_ledger WHERE request_id = '$1'")
        [ -n "$ROW" ] && return
        sleep 0.25
    done
}
column() { echo "$ROW" | cut -d'|' -f"$1"; }

# Pico-USD of $1 tokens in and $2 out, at $3 and $4 nano-USD per token: 2 USD per million tokens is 2000.
pico() { echo $((($1 * $3 + $2 * $4) * 1000)); }
# Pico-USD as the contract writes USD: the shortest exact decimal.
usd() {
    local whole=$(($1 / 1000000000000)) fraction
    fraction=$(printf '%012d' $(($1 % 1000000000000)) | sed 's/0*$//')
    echo "$whole${fraction:+.$fraction}"
}

reset_mock || {
    echo "FAIL preflight: the mock does not answer at $MOCK"
    exit 1
}
curl -fsS --max-time 5 "$GATEWAY/actuator/health" >/dev/null || {
    echo "FAIL preflight: the gateway does not answer at $GATEWAY"
    exit 1
}
sql "SELECT 1 FROM usage_ledger LIMIT 1" >/dev/null || {
    echo "FAIL preflight: compose Postgres has no usage_ledger; is this gateway build running?"
    exit 1
}
seed_prices
team_key_create
# A request ID keeps milliseconds: a call in the same one as a price could be before it.
sleep 0.1

# 1 and 2. $1 name, $2 path, $3 body, $4 operation, $5 model, $6 and $7 the seeded rates in nano-USD per token,
# $8 the output tokens expected.
priced() {
    local name=$1 cost
    post "$2" "$3"
    check "$name status" "$STATUS" 200
    row "$(header x-request-id)"
    check "$name row" "$(echo "$ROW" | cut -d'|' -f1-4)" "$4|answered|$TEAM_ID|$5"
    check_same "$name input tokens" "$(column 5)" "$(member prompt_tokens)"
    check "$name output tokens" "$(column 6)" "$8"
    cost=$(pico "$(column 5)" "$(column 6)" "$6" "$7")
    check_same "$name row cost" "$(column 8)" "$cost"
    check_same "$name header cost" "$(header x-gateway-cost-usd)" "$(usd "$cost")"
}
scenario mock-chat '{"otherwise":{"usage":{"promptTokens":100,"completionTokens":40}}}'
scenario mock-claude '{"otherwise":{"usage":{"promptTokens":100,"completionTokens":40}}}'
priced "1 chat" "$CHAT" "$(chat_body mock-chat)" chat mock-chat 2000 8000 40
priced "2 anthropic" "$CHAT" "$(chat_body mock-claude)" chat mock-claude 3000 15000 40
priced "2 embedding" "$EMBEDDINGS" '{"model":"mock-embed","input":"Hi","dimensions":4}' embeddings mock-embed 30 0 0

# 3. A stream, with and without include_usage.
post "$CHAT" "$(chat_body mock-chat "$ASKING")"
check "3 asked status" "$STATUS" 200
row "$(header x-request-id)"
check_same "3 chunk cost" "$(member cost_usd)" "$(usd "$(column 8)")"
check "3 frames with a cost" "$(grep -c '"cost_usd"' "$BODY")" 1
check "3 no cost header" "$(header x-gateway-cost-usd)" ""
post "$CHAT" "$(chat_body mock-chat ',"stream":true')"
check_lacks "3 silent: no llmgw" "$BODY" '"llmgw"'
row "$(header x-request-id)"
check "3 silent: a priced row" "$(column 8)" "$(pico 100 40 2000 8000)"

# 4. No price.
post "$CHAT" "$(chat_body "mock-$RUN-unpriced")"
check "4 status" "$STATUS" 200
check "4 no cost header" "$(header x-gateway-cost-usd)" ""
row "$(header x-request-id)"
check_same "4 tokens" "$(column 5)" "$(member prompt_tokens)"
check "4 cost and reason" "$(echo "$ROW" | cut -d'|' -f8,9)" "|no_price"

# 5. Usage omitted by the provider.
scenario mock-chat '{"otherwise":{"usage":{"omit":true}}}'
post "$CHAT" "$(chat_body mock-chat "$ASKING")"
if grep -qE '"llmgw":\{"usage_estimated":true,"cost_usd":"[0-9.]+"\}' "$BODY"; then pass "5 one llmgw object"; else
    fail "5 one llmgw object" "$(tail -c 400 "$BODY")"
fi
row "$(header x-request-id)"
check "5 estimated row" "$(column 7)" t
check_same "5 cost" "$(member cost_usd)" "$(usd "$(column 8)")"

# 6. A refusal: the row of a later call is there, so an earlier one would be too.
scenario mock-chat '{"otherwise":{"error":{"status":429}}}'
post "$CHAT" "$(chat_body mock-chat)"
check "6 chat status" "$STATUS" 429
refused=$(header x-request-id)
post "$CHAT" "$(chat_body mock-chat ',"stream":true')"
check "6 stream status" "$STATUS" 429
refused_stream=$(header x-request-id)
reset_mock
post "$CHAT" "$(chat_body mock-chat)"
row "$(header x-request-id)"
check "6 a later row is there" "$(column 2)" answered
check "6 no row" "$(sql "SELECT count(*) FROM usage_ledger WHERE request_id IN ('$refused', '$refused_stream')")" 0

# 7. A stream the client cuts.
scenario mock-chat "{\"otherwise\":{\"latency\":{\"perTokenMs\":100},\"content\":{\"mode\":\"fixed\",\"text\":\"$(printf 'word %.0s' {1..50})\"}}}"
curl -sS -N --max-time 1 -D "$HEADERS" -o "$BODY" -H "@$TEAM_KEY_HEADER" -H 'Content-Type: application/json' \
    --data "$(chat_body mock-chat ',"stream":true')" "$GATEWAY$CHAT" 2>/dev/null
row "$(header x-request-id)"
check "7 one row" "$(echo "$ROW" | wc -l | tr -d ' ')" 1
check "7 outcome" "$(column 2)" cancelled
check "7 estimated" "$(column 7)" t
if [ "$(column 8)" -gt 0 ] 2>/dev/null; then pass "7 priced"; else fail "7 priced" "$ROW"; fi

# 8. A non-stream call whose client gives up. It gets no reply, so its ID comes from the mock's journal.
reset_mock
scenario mock-chat '{"otherwise":{"fault":{"kind":"hang"}}}'
curl -sS --max-time 1 -o /dev/null -H "@$TEAM_KEY_HEADER" -H 'Content-Type: application/json' \
    --data "$(chat_body mock-chat)" "$GATEWAY$CHAT" 2>/dev/null
# The mock may journal the call only after the client has left.
left=
for _ in $(seq 20); do
    left=$(curl -fsS --max-time 5 "$MOCK/__mock/requests" | grep -oE '"x-client-request-id":\["[^"]+"' | cut -d'"' -f4)
    [ -n "$left" ] && break
    sleep 0.25
done
row "$left"
check "8 row" "$(echo "$ROW" | cut -d'|' -f2,5-9)" "cancelled|||||usage_unknown"
reset_mock

# 9. 200 calls at concurrency 16.
mkdir "$TMP/many"
seq 200 | xargs -P 16 -I{} curl -sS --max-time 30 -o /dev/null -D "$TMP/many/{}" -H "@$TEAM_KEY_HEADER" \
    -H 'Content-Type: application/json' --data "$(chat_body mock-chat)" "$GATEWAY$CHAT"
cat "$TMP/many"/* | tr -d '\r' | sed -n 's/^x-request-id: *//Ip' | grep -E "$UUID" | sort -u >"$TMP/ids"
check "9 distinct request IDs" "$(wc -l <"$TMP/ids" | tr -d ' ')" 200
in_list=$(sed "s/.*/'&'/" "$TMP/ids" | paste -sd, -)
count=0
for _ in $(seq 20); do
    count=$(sql "SELECT count(*) FROM usage_ledger WHERE request_id IN (${in_list:-NULL})")
    [ "$count" = 200 ] && break
    sleep 0.25
done
check "9 rows" "$count" 200

# 10. Postgres hung for 5 s: past store-timeout, so the writer sees the outage.
if [ "${PG_FAULT:-}" = 1 ]; then
    log_start=0
    [ -n "${GATEWAY_LOG:-}" ] && log_start=$(wc -l <"$GATEWAY_LOG")
    post "$CHAT" "$(chat_body mock-chat)"
    check "10 chat before" "$STATUS" 200
    docker compose -f "$ROOT/deploy/compose.yaml" pause postgres >/dev/null && paused=1
    [ -n "$paused" ] && pass "10 Postgres paused" || fail "10 Postgres paused" "docker compose pause postgres failed"
    : >"$TMP/during"
    slow=0
    for _ in $(seq 10); do
        post "$CHAT" "$(chat_body mock-chat)"
        [ "$STATUS" = 200 ] || fail "10 chat during" "$STATUS"
        awk -v t="$TOOK" 'BEGIN { exit !(t > 0.5) }' && slow=$((slow + 1))
        header x-request-id >>"$TMP/during"
        sleep 0.5
    done
    check "10 calls over 0.5 s" "$slow" 0
    docker compose -f "$ROOT/deploy/compose.yaml" unpause postgres >/dev/null && paused=""
    in_list=$(sed "s/.*/'&'/" "$TMP/during" | paste -sd, -)
    for _ in $(seq 60); do
        count=$(sql "SELECT count(*) FROM usage_ledger WHERE request_id IN ($in_list)")
        [ "$count" = 10 ] && break
        sleep 0.25
    done
    check "10 one row each after it" "$count" 10
    if [ -n "${GATEWAY_LOG:-}" ]; then
        sleep 0.5
        tail -n "+$((log_start + 1))" "$GATEWAY_LOG" >"$TMP/log"
        check "10 one WARN" "$(grep -c 'Usage ledger appends fail' "$TMP/log")" 1
        check "10 one INFO" "$(grep -c 'Usage ledger appends work again' "$TMP/log")" 1
        check "10 no loss" "$(grep -c 'Usage events lost' "$TMP/log")" 0
    else
        skip "10 log" "set GATEWAY_LOG"
    fi
else
    skip "10 Postgres hung" "set PG_FAULT=1"
fi

# 11. No text.
canary="canary$$x$RANDOM"
scenario mock-chat "{\"otherwise\":{\"content\":{\"mode\":\"fixed\",\"text\":\"${canary}completion\"}}}"
post "$CHAT" "$(chat_body mock-chat "" "${canary}prompt")"
row "$(header x-request-id)"
check "11 the call has a row" "$(column 2)" answered
check "11 no canary in the ledger" \
    "$(sql "SELECT count(*) FROM usage_ledger l WHERE team_id = '$TEAM_ID' AND l::text LIKE '%$canary%'")" 0
if [ -n "${GATEWAY_LOG:-}" ]; then
    check_lacks "11 no canary in the log" "$GATEWAY_LOG" "$canary"
else
    skip "11 log" "set GATEWAY_LOG"
fi

skip "12 SIGTERM" "manual: 200 calls then SIGTERM gives 200 rows; with Postgres paused it ends in shutdown-timeout plus its usual time, with one ERROR"
skip "13 SIGKILL" "manual, informational: 200 calls then SIGKILL; report how many rows are missing"

# 14. Latency, informational: compare with the last baseline in docs/knowledge/runs/.
reset_mock
median_ms() { sort -n | awk '{ v[NR] = $1 } END { printf "%.2f", v[int((NR + 1) / 2)] * 1000 }'; }
median=$(for _ in $(seq 50); do
    post "$CHAT" "$(chat_body mock-chat)"
    echo "$TOOK"
done | median_ms)
echo "INFO 14 chat through the gateway: $median ms (median of 50)"
skip "14 the existing scripts" "run chat-completions.sh, streaming.sh, anthropic.sh, embeddings.sh, prices.sh and auth.sh"

reset_mock
exit "$failed"
