#!/usr/bin/env bash
# Exercises tracing from a request to Jaeger, through the real collector (OBS-01 section 8, the gateway-smoke skill).
# Needs gateway-app (profile `local`, which exports), mock-provider and the whole compose stack already running; it
# never starts or stops either app, and it resets the mock. It calls no real provider: `local` points the adapters at
# the mock. Needs Python 3, to read Jaeger's replies.
# Usage, from anywhere: bash tools/smoke/tracing.sh
# Optional environment:
#   GATEWAY, MOCK, JAEGER   base URLs, default http://127.0.0.1:8080, :8090 and :16686
#   GATEWAY_LOG             the gateway's log file; turns on the log half of scenario 6
#   COLLECTOR_FAULT=1       runs scenario 6: stops compose's otel-collector, then starts it again. The gateway warns once
#                           in 5 minutes, so run it once per start of the gateway
#   SMOKE_ADMIN_KEY         the admin key, default the `local` profile's fake
# Prints "PASS <check>", "SKIP <check>: <why>" or "FAIL <check>: <evidence>" per check, runs every check and exits 1
# if any failed. No other client may use the gateway meanwhile: each request must be alone in its time window.
# Scenario 7 (SIGTERM with the collector stopped) stays manual.
set -u

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
GATEWAY="${GATEWAY:-http://127.0.0.1:8080}"
MOCK="${MOCK:-http://127.0.0.1:8090}"
JAEGER="${JAEGER:-http://127.0.0.1:16686}"
ROUTE="/v1/chat/completions"
EMBEDDINGS="/v1/embeddings"
TEAMS="/admin/v1/teams"
PROMPT="canary-prompt"
COMPLETION="canarycompletion"
PATH_CANARY="canary-path"
KEY_CANARY="canary-key"
CALLER_TRACE="0af7651916cd43dd8448eb211c80319c"
TMP="$(mktemp -d)"
HEADERS="$TMP/headers"
BODY="$TMP/body"
REPLY="$TMP/reply"
EVERY_REPLY="$TMP/every-reply"
stopped=""
PYTHON=""

restore() {
    [ -n "$stopped" ] && docker compose -f "$ROOT/deploy/compose.yaml" start otel-collector >/dev/null 2>&1
    rm -rf "$TMP"
}
trap restore EXIT

# shellcheck source=tools/smoke/team-key.sh
. "$(dirname "$0")/team-key.sh"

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
check_has() {
    local name=$1 file=$2 needle=$3
    if grep -qF -- "$needle" "$file"; then pass "$name"; else fail "$name" "no '$needle' in: $(cut -c1-300 "$file")"; fi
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

# Reads one reply of Jaeger's v3 API: `count`, `tree` ("name" or "name < parent", sorted, joined by " | "),
# `traces`, `links`, and `attr <span name prefix> <key>`. Prints nothing when it finds nothing.
cat >"$TMP/spans.py" <<'PY'
import json
import sys


def plain(value):
    (kind, inner), = value.items()
    if kind == "arrayValue":
        return ",".join(plain(item) for item in inner.get("values", []))
    return str(inner).lower() if kind == "boolValue" else str(inner)


try:
    with open(sys.argv[1], encoding="utf-8") as reply:
        result = json.load(reply).get("result", {})
except (OSError, ValueError):
    result = {}
spans = [s for r in result.get("resourceSpans", []) for scope in r.get("scopeSpans", []) for s in scope["spans"]]
names = {s["spanId"]: s["name"] for s in spans}
command = sys.argv[2]
if command == "count":
    print(len(spans))
elif command == "tree":
    parents = [(s["name"], s.get("parentSpanId")) for s in spans]
    print(" | ".join(sorted(n if not p else f"{n} < {names.get(p, 'unknown')}" for n, p in parents)))
elif command == "traces":
    print(",".join(sorted({s["traceId"] for s in spans})))
elif command == "links":
    print(",".join(link["traceId"] for s in spans for link in s.get("links", [])))
elif command == "attr":
    for span in spans:
        if span["name"].startswith(sys.argv[3]):
            for attribute in span.get("attributes", []):
                if attribute["key"] == sys.argv[4]:
                    print(plain(attribute["value"]))
PY
spans() { "$PYTHON" -I "$TMP/spans.py" "$REPLY" "$@"; }

instant() { date -u +%Y-%m-%dT%H:%M:%S.%NZ; }
# Sends one request with curl's arguments; sets $STATUS, $ID and the window [$FROM, $TO] that its trace starts in.
send() {
    sleep 0.05
    FROM=$(instant)
    STATUS=$(curl -sS -N --max-time 30 -o "$BODY" -D "$HEADERS" -w '%{http_code}' "$@")
    TO=$(instant)
    ID=$(tr -d '\r' <"$HEADERS" | sed -n 's/^x-request-id: *//Ip' | tail -1)
}
post() {
    local route=$1 body=$2
    shift 2
    send -H "@$TEAM_KEY_HEADER" -H 'Content-Type: application/json' "$@" --data "$body" "$GATEWAY$route"
}
search() {
    curl -sS --max-time 5 -o "$REPLY" -G "$JAEGER/api/v3/traces" --data-urlencode "query.service_name=gateway-app" \
        --data-urlencode "query.start_time_min=$FROM" --data-urlencode "query.start_time_max=$TO"
}
# Polls the last request's window until its reply holds the request ID and $1 spans, for up to $2 seconds. An empty
# search is a 404 in Jaeger, so it only means "not yet".
await_spans() {
    local expected=$1 seconds=${2:-30} deadline
    deadline=$(($(date +%s) + seconds))
    [ -n "$ID" ] || return 1
    while :; do
        : >"$REPLY"
        search 2>/dev/null
        if grep -qF -- "$ID" "$REPLY" && [ "$(spans count)" -ge "$expected" ]; then
            cat "$REPLY" >>"$EVERY_REPLY"
            return 0
        fi
        [ "$(date +%s)" -lt "$deadline" ] || return 1
        sleep 1
    done
}
# One trace for the last request, with exactly the spans of $2, of which there are $3.
check_tree() {
    local name=$1 tree=$2 count=$3
    if await_spans "$count"; then
        check "$name spans" "$(spans tree)" "$tree"
        check "$name request ID" "$(spans attr "${tree##*< }" http.response.header.x-request-id)" "$ID"
    else
        fail "$name spans" "request '$ID' with $count spans not in Jaeger after 30 s: $(cut -c1-300 "$REPLY")"
    fi
}
usage_member() { grep -oE "\"$1\":[0-9]+" "$BODY" | tail -1 | cut -d: -f2; }
chat_body() {
    printf '{"model":"mock-chat","messages":[{"role":"user","content":"%s"}]%s}' "$PROMPT" "${1:-}"
}

for candidate in python3 python; do
    if "$candidate" -c 'import json' >/dev/null 2>&1; then
        PYTHON=$candidate
        break
    fi
done
[ -n "$PYTHON" ] || {
    echo "FAIL preflight: neither python3 nor python runs"
    exit 1
}
curl -fsS --max-time 5 "$GATEWAY/actuator/health" >/dev/null || {
    echo "FAIL preflight: no gateway at $GATEWAY"
    exit 1
}
curl -fsS --max-time 5 -X POST "$MOCK/__mock/reset" >/dev/null || {
    echo "FAIL preflight: no mock at $MOCK"
    exit 1
}
curl -fsS --max-time 5 -o /dev/null "$JAEGER/" || {
    echo "FAIL preflight: no Jaeger at $JAEGER"
    exit 1
}
team_key_create
curl -fsS --max-time 5 -X PUT -H 'Content-Type: application/json' \
    --data "{\"otherwise\":{\"content\":{\"mode\":\"fixed\",\"text\":\"$COMPLETION one two\"}}}" \
    "$MOCK/__mock/scenarios/mock-chat" >/dev/null || fail "scenario" "the mock refused it"

CHAT_TREE="POST $ROUTE | auth < POST $ROUTE | chat mock-chat < POST $ROUTE"

# 1 and 2. Each kind of call, its spans, and its tokens as the reply counts them.
post "$ROUTE" "$(chat_body)"
check "1 chat status" "$STATUS" 200
check_has "5 the completion canary is in play" "$BODY" "$COMPLETION"
check_tree "1 chat" "$CHAT_TREE" 3
check_same "2 chat input tokens" "$(spans attr chat gen_ai.usage.input_tokens)" "$(usage_member prompt_tokens)"
check_same "2 chat output tokens" "$(spans attr chat gen_ai.usage.output_tokens)" "$(usage_member completion_tokens)"
check "2 chat is not a stream" "$(spans attr chat gen_ai.request.stream)" ""

post "$ROUTE" "$(chat_body ',"stream":true,"stream_options":{"include_usage":true}')"
check "1 stream status" "$STATUS" 200
check_tree "1 stream" "$CHAT_TREE" 3
check "2 stream flag" "$(spans attr chat gen_ai.request.stream)" "true"
if spans attr chat gen_ai.response.time_to_first_chunk | grep -qE '^[0-9.]+(e-[0-9]+)?$'; then
    pass "2 time to first chunk"
else
    fail "2 time to first chunk" "'$(spans attr chat gen_ai.response.time_to_first_chunk)'"
fi
check_same "2 stream input tokens" "$(spans attr chat gen_ai.usage.input_tokens)" "$(usage_member prompt_tokens)"
check_same "2 stream output tokens" "$(spans attr chat gen_ai.usage.output_tokens)" "$(usage_member completion_tokens)"

post "$EMBEDDINGS" "{\"model\":\"mock-embed\",\"input\":\"$PROMPT\"}"
check "1 embeddings status" "$STATUS" 200
check_tree "1 embeddings" "POST $EMBEDDINGS | auth < POST $EMBEDDINGS | embeddings mock-embed < POST $EMBEDDINGS" 3
check_same "2 embeddings tokens" "$(spans attr embeddings gen_ai.usage.input_tokens)" "$(usage_member prompt_tokens)"

send -H "@$ADMIN_HEADER" "$GATEWAY$TEAMS"
check "1 admin status" "$STATUS" 200
check_tree "1 admin" "GET $TEAMS | auth < GET $TEAMS" 2
check "1 admin scope" "$(spans attr auth llmgw.auth.scope)" "admin"

# 3. A refused key and an unknown path are traced, and neither the key nor the path is in the trace.
send -H "Authorization: Bearer $KEY_CANARY" "$GATEWAY$ROUTE"
check "3 refused status" "$STATUS" 401
check_tree "3 refused" "GET | auth < GET" 2
check "3 refused code" "$(spans attr GET llmgw.error.code)" "invalid_api_key"
check_lacks "3 no key in the trace" "$REPLY" "$KEY_CANARY"
send "$GATEWAY/$PATH_CANARY?q=$PATH_CANARY"
check "3 unknown path status" "$STATUS" 404
check_tree "3 unknown path" "GET" 1
check "3 unknown path span status" "$(spans attr GET http.response.status_code)" 404
check_lacks "3 no path in the trace" "$REPLY" "$PATH_CANARY"

# 4. A caller's trace ID, with its sampled flag off, is a link on a trace of our own.
post "$ROUTE" "$(chat_body)" -H "traceparent: 00-$CALLER_TRACE-b7ad6b7169203331-00"
check_tree "4 traceparent" "$CHAT_TREE" 3
check "4 link to the caller" "$(spans links)" "$CALLER_TRACE"
if [ -n "$(spans traces)" ] && [ "$(spans traces)" != "$CALLER_TRACE" ]; then
    pass "4 a trace ID of our own"
else
    fail "4 a trace ID of our own" "'$(spans traces)'"
fi

# 5. Every reply read above held its request ID before it was kept, so none of them is empty.
check_lacks "5 no prompt in any trace" "$EVERY_REPLY" "$PROMPT"
check_lacks "5 no completion in any trace" "$EVERY_REPLY" "$COMPLETION"

# 6. A collector outage costs no request and no ERROR line.
if [ "${COLLECTOR_FAULT:-0}" = 1 ]; then
    [ -n "${GATEWAY_LOG:-}" ] && MARK=$(wc -l <"$GATEWAY_LOG")
    stopped=1
    if docker compose -f "$ROOT/deploy/compose.yaml" stop otel-collector >/dev/null 2>&1; then
        pass "6 collector stopped"
    else
        fail "6 collector stopped" "docker compose stop otel-collector failed"
    fi
    statuses=$(for _ in $(seq 50); do
        post "$ROUTE" "$(chat_body)"
        echo "$STATUS"
    done | sort | uniq -c | tr -s ' ' | sed 's/^ //')
    check "6 50 requests during the outage" "$statuses" "50 200"
    if [ -n "${GATEWAY_LOG:-}" ]; then
        since() { tail -n "+$((MARK + 1))" "$GATEWAY_LOG"; }
        for _ in $(seq 30); do
            since | grep -qF 'Exporting traces fails' && break
            sleep 1
        done
        # A second export fails too, and must not warn again.
        post "$ROUTE" "$(chat_body)"
        sleep 7
        check "6 one WARN" "$(since | grep -cF 'Exporting traces fails')" 1
        check "6 no ERROR" "$(since | grep -c ' ERROR ')" 0
    else
        skip "6 log lines" "set GATEWAY_LOG"
    fi
    if docker compose -f "$ROOT/deploy/compose.yaml" start otel-collector >/dev/null 2>&1; then
        stopped=""
    else
        fail "6 collector started again" "docker compose start otel-collector failed"
    fi
    # The spans of the outage are lost, and the collector needs a moment, so each try is a new request.
    recovered=""
    for _ in $(seq 10); do
        post "$ROUTE" "$(chat_body)"
        if await_spans 3 6; then
            recovered=1
            break
        fi
    done
    if [ -n "$recovered" ]; then pass "6 traces arrive again"; else
        fail "6 traces arrive again" "no trace of a new request within 60 s of the restart"
    fi
else
    skip "6 collector outage" "set COLLECTOR_FAULT=1"
fi

skip "7 shutdown with the collector stopped" "by hand: SIGTERM the gateway and note the time"

curl -fsS --max-time 5 -X POST "$MOCK/__mock/reset" >/dev/null
exit "$failed"
