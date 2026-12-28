#!/usr/bin/env bash
# Exercises the price catalog's admin API over real HTTP (COST-01 section 8, the gateway-smoke skill).
# Needs gateway-app (profile `local`), mock-provider and compose Postgres already running; it never starts or stops
# either app, and it resets the mock. It calls no real provider, and every price it enters is invented.
# Usage, from anywhere: bash tools/smoke/prices.sh
# Optional environment:
#   GATEWAY, MOCK   base URLs, default http://127.0.0.1:8080 and http://127.0.0.1:8090
#   PG_FAULT=1      runs scenario 7: pauses compose Postgres, then restores the stack as found
#   SMOKE_ADMIN_KEY the admin key, default the `local` profile's fake
# Prints "PASS <check>", "SKIP <check>: <why>" or "FAIL <check>: <evidence>" per check, runs every check and exits 1
# if any failed. Price rows cannot be deleted, so each run uses model names of its own. Scenarios 9 (a restart) and 10
# (two gateways) start processes, so they stay manual.
set -u

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
GATEWAY="${GATEWAY:-http://127.0.0.1:8080}"
MOCK="${MOCK:-http://127.0.0.1:8090}"
ROUTE="/v1/chat/completions"
RUN="$(date +%s)-$$"
RATES='"input":"3","output":"15"'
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
within() {
    local name=$1 seconds=$2 limit=$3
    if awk -v t="$seconds" -v l="$limit" 'BEGIN { exit !(t <= l) }'; then
        pass "$name"
    else
        fail "$name" "$seconds s"
    fi
}

# Sets $STATUS and $TOOK (seconds) and fills $HEADERS and $BODY. The arguments are curl's.
call() {
    local timing
    timing=$(curl -sS --max-time 30 -o "$BODY" -D "$HEADERS" -w '%{http_code} %{time_total}' "$@")
    STATUS=${timing%% *}
    TOOK=${timing##* }
}
header() { tr -d '\r' <"$HEADERS" | sed -n "s/^$1: *//Ip" | tail -1; }
error_code() { sed -n 's/.*"code":"\([^"]*\)".*/\1/p' "$1"; }
error_param() { sed -n 's/.*"param":"\([^"]*\)".*/\1/p' "$1"; }
chat() {
    call -H "@$TEAM_KEY_HEADER" -H 'Content-Type: application/json' \
        --data '{"model":"mock-chat","messages":[{"role":"user","content":"Hi"}]}' "$GATEWAY$ROUTE"
}

# A UUIDv7 older than any row of this run: IDs start with their milliseconds, so the list below needs one page.
millis_hex=$(printf '%012x' $(($(date +%s%3N) - 1000)))
CURSOR="${millis_hex:0:8}-${millis_hex:8:4}-7000-8000-000000000000"
list() { call -H "@$ADMIN_HEADER" "$GATEWAY$PRICES?limit=100&after=$CURSOR"; }
# The row with ID $1 in the last list, on one line; and its in_effect.
row() { sed 's/{"id":/\n&/g' "$BODY" | grep -F "{\"id\":\"$1\""; }
in_effect() { row "$1" | sed -n 's/.*"in_effect":\([a-z]*\).*/\1/p'; }

curl -fsS --max-time 5 -X POST "$MOCK/__mock/reset" >/dev/null || {
    echo "FAIL preflight: the mock does not answer at $MOCK"
    exit 1
}
curl -fsS --max-time 5 "$GATEWAY/actuator/health" >/dev/null || {
    echo "FAIL preflight: the gateway does not answer at $GATEWAY"
    exit 1
}
team_key_create

# 1. No key and a team key, on both routes.
call "$GATEWAY$PRICES"
check "1 GET no key status" "$STATUS" 401
check "1 GET no key code" "$(error_code "$BODY")" missing_api_key
check "1 no-store" "$(header cache-control)" no-store
body=$(price_body openai "mock-$RUN-auth" "$RATES")
call -H 'Content-Type: application/json' --data "$body" "$GATEWAY$PRICES"
check "1 POST no key status" "$STATUS" 401
call -H "@$TEAM_KEY_HEADER" "$GATEWAY$PRICES"
check "1 GET team key status" "$STATUS" 401
check "1 GET team key code" "$(error_code "$BODY")" invalid_api_key
call -H "@$TEAM_KEY_HEADER" -H 'Content-Type: application/json' --data "$body" "$GATEWAY$PRICES"
check "1 POST team key status" "$STATUS" 401

# 2. Invented prices for the mock models. seed_prices checks 201 and in_effect, and ends the script on anything else.
seed_prices
pass "2 four prices entered, each in effect"
check "2 shortest form" "$(price_member cache_read)" 0.3
check "2 tier default" "$(price_member service_tier)" standard

# 3. Refused values, each with its param. The model is unused, so a price that slips through changes no other scenario.
refused() {
    local name=$1 param=$2
    price_post "$3"
    check "3 $name status" "$PRICE_STATUS" 400
    check "3 $name param" "$(error_param "$PRICE_REPLY")" "$param"
}
bad="mock-$RUN-bad"
refused "a JSON number" usd_per_million_tokens.input "$(price_body openai "$bad" '"input":3,"output":"15"')"
refused "seven decimals" usd_per_million_tokens.output \
    "$(price_body openai "$bad" '"input":"3","output":"0.1234567"')"
refused "a past start" effective_from \
    "$(price_body openai "$bad" "$RATES" '"effective_from":"2020-01-01T00:00:00Z"')"
refused "an unknown member" "" "$(price_body openai "$bad" "$RATES" '"currency":"EUR"')"
refused "an unknown provider" provider "$(price_body nobody "$bad" "$RATES")"

# 4. A second price for one model supersedes the first, and both stay listed.
price_post "$(price_body openai "mock-$RUN" "$RATES")"
first=$(price_member id)
check "4 first in effect" "$(price_member in_effect)" true
price_post "$(price_body openai "mock-$RUN" '"input":"4","output":"16"')"
second=$(price_member id)
check "4 second in effect" "$(price_member in_effect)" true
list
check "4 list status" "$STATUS" 200
check "4 first no longer in effect" "$(in_effect "$first")" false
check "4 second in effect in the list" "$(in_effect "$second")" true

# 5. A scheduled price starts with no write and no other call.
start=$(date -u -d '+3 seconds' +%FT%T.%3NZ)
price_post "$(price_body openai "mock-$RUN-later" "$RATES" "\"effective_from\":\"$start\"")"
later=$(price_member id)
check "5 before its start" "$(price_member in_effect)" false
sleep 4
list
check "5 after its start" "$(in_effect "$later")" true

# 6. No method changes or removes a price.
before=$(row "$second")
for method in DELETE PUT PATCH; do
    call -X "$method" -H "@$ADMIN_HEADER" "$GATEWAY$PRICES"
    check "6 $method status" "$STATUS" 405
    check "6 $method Allow" "$(header allow)" "GET, POST"
done
list
check_same "6 the row is unchanged" "$(row "$second")" "$before"

# 7. Postgres hung: both routes fail fast, and /v1 does not notice.
if [ "${PG_FAULT:-}" = 1 ]; then
    chat
    check "7 chat before" "$STATUS" 200
    docker compose -f "$ROOT/deploy/compose.yaml" pause postgres >/dev/null && paused=1
    [ -n "$paused" ] && pass "7 Postgres paused" || fail "7 Postgres paused" "docker compose pause postgres failed"
    list
    check "7 GET status" "$STATUS" 503
    check "7 GET code" "$(error_code "$BODY")" price_store_unavailable
    within "7 GET within 1.5 s" "$TOOK" 1.5
    call -H "@$ADMIN_HEADER" -H 'Content-Type: application/json' \
        --data "$(price_body openai "mock-$RUN-outage" "$RATES")" "$GATEWAY$PRICES"
    check "7 POST status" "$STATUS" 503
    check "7 POST code" "$(error_code "$BODY")" price_store_unavailable
    within "7 POST within 1.5 s" "$TOOK" 1.5
    chat
    check "7 chat with a cached key" "$STATUS" 200
    docker compose -f "$ROOT/deploy/compose.yaml" unpause postgres >/dev/null && paused=""
    recovered=""
    for _ in $(seq 40); do
        list
        if [ "$STATUS" = 200 ]; then
            recovered=1
            break
        fi
        sleep 0.25
    done
    [ -n "$recovered" ] && pass "7 recovery" || fail "7 recovery" "still $STATUS"
    check "7 in effect after it" "$(in_effect "$second")" true
else
    skip "7 Postgres hung" "set PG_FAULT=1"
fi

skip "8 replies as before" "run chat-completions.sh, streaming.sh, anthropic.sh and embeddings.sh"
skip "9 restart" "manual: after a gateway restart the first GET shows the same prices and in_effect"
skip "10 two gateways" "manual: with LLMGW_PRICES_REFRESH_INTERVAL=3s, a price added on one reaches the other in 3 s"

curl -fsS --max-time 5 -X POST "$MOCK/__mock/reset" >/dev/null
exit "$failed"
