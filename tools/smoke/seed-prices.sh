#!/usr/bin/env bash
# Sourced by the smoke scripts, after team-key.sh: enters invented prices through the admin API, never SQL (COST-01
# section 8). Needs GATEWAY, TMP and ADMIN_HEADER set by the caller, and a gateway already answering.
#   price_body PROVIDER MODEL RATES [MEMBERS]   prints a request body; RATES and MEMBERS are JSON members
#   price_post BODY        POSTs it; sets PRICE_STATUS, and leaves the reply in $PRICE_REPLY
#   price_member NAME      the member of the last reply: a string, a boolean or null
#   seed_prices            one price for each mock model: mock-chat, mock-chat-mini, mock-embed (openai) and mock-claude
#                          (anthropic, all five rates). Each run adds rows, which supersede the last run's equal ones
# The numbers belong to no vendor (ADR-COST-01-001). USD per million tokens, as decimal strings.

PRICES="/admin/v1/prices"
PRICE_REPLY="$TMP/price-reply"

price_body() {
    printf '{"provider":"%s","model":"%s"%s,"usd_per_million_tokens":{%s}}' "$1" "$2" "${4:+,$4}" "$3"
}

price_post() {
    PRICE_STATUS=$(curl -sS --max-time 10 -o "$PRICE_REPLY" -w '%{http_code}' -H "@$ADMIN_HEADER" \
        -H 'Content-Type: application/json' --data "$1" "$GATEWAY$PRICES")
}

price_member() { sed -n "s/.*\"$1\":\"\{0,1\}\([^\",}]*\).*/\1/p" "$PRICE_REPLY"; }

seed_price() {
    price_post "$(price_body "$1" "$2" "$3")"
    if [ "$PRICE_STATUS" != 201 ] || [ "$(price_member in_effect)" != true ]; then
        echo "FAIL seed prices: $2 gave $PRICE_STATUS: $(cut -c1-300 "$PRICE_REPLY")"
        exit 1
    fi
}

seed_prices() {
    seed_price openai mock-chat '"input":"2","output":"8","cache_read":"0.5"'
    seed_price openai mock-chat-mini '"input":"0.2","output":"0.8","cache_read":"0.05"'
    seed_price openai mock-embed '"input":"0.03","output":"0"'
    seed_price anthropic mock-claude \
        '"input":"3","output":"15","cache_read":"0.30","cache_write":"3.75","cache_write_long":"6"'
}
