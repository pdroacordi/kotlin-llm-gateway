package io.github.pdroacordi.llmgateway.gateway.app.request

/** Header names and MDC keys of the request context (FND-04 section 4). Contract values, not tunables. */
object GatewayHeaders {
    /** OpenAI's response header; always gateway-generated. */
    const val REQUEST_ID = "x-request-id"

    /** OpenAI's `X-Client-Request-Id`; validated and echoed. */
    const val CLIENT_REQUEST_ID = "x-client-request-id"

    /** Extension: which deployment answered, on a 200. */
    const val DEPLOYMENT = "x-gateway-deployment"

    /** Extension: `true` when the provider omitted usage and the gateway estimated it (ADR-GW-01-011). */
    const val USAGE_ESTIMATED = "x-gateway-usage-estimated"

    /** Extension: USD, exact, for a non-stream 200. Absent when no cost is known, which never means free. */
    const val COST_USD = "x-gateway-cost-usd"

    /** Extension: `hit`, `miss` or `bypass`, on a 200 to a non-stream chat of a team with the cache on. */
    const val CACHE = "x-gateway-cache"

    /** Extension, of the request: the seconds this reply may be stored for (ADR-CACHE-01-004). */
    const val CACHE_TTL = "x-gateway-cache-ttl"

    // OpenAI's names (RL-01 section 4). Absent means that nothing is known, never that there is no limit.
    const val LIMIT_REQUESTS = "x-ratelimit-limit-requests"
    const val REMAINING_REQUESTS = "x-ratelimit-remaining-requests"
    const val RESET_REQUESTS = "x-ratelimit-reset-requests"
    const val LIMIT_TOKENS = "x-ratelimit-limit-tokens"
    const val REMAINING_TOKENS = "x-ratelimit-remaining-tokens"
    const val RESET_TOKENS = "x-ratelimit-reset-tokens"

    /** nginx honours it per response: one header removes the commonest cause of a buffered stream. */
    const val ACCEL_BUFFERING = "x-accel-buffering"

    // Must match logging.pattern.correlation in application.yaml.
    const val MDC_REQUEST_ID = "requestId"
    const val MDC_CLIENT_REQUEST_ID = "clientRequestId"
    const val MDC_TEAM_ID = "teamId"
    const val MDC_TRACE_ID = "traceId"
}
