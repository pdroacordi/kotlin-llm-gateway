package io.github.pdroacordi.llmgateway.gateway.core.error

import io.github.pdroacordi.llmgateway.gateway.core.ratelimit.LimitKind
import io.github.pdroacordi.llmgateway.gateway.core.request.RequestId
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Named.named
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import org.junit.jupiter.params.provider.ValueSource
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

// One case per row of FND-04 section 4, "Implemented by FND-04", and of section 4 of GW-01, GW-04, GW-05, COST-01,
// COST-02, RL-01 and CACHE-01.
class ErrorReplyTest {
    @ParameterizedTest(name = "{0}")
    @MethodSource("rows")
    fun `each implemented variant maps to its contract row`(
        error: GatewayError,
        expected: ErrorReply,
    ) {
        assertEquals(expected, error.toReply(REQUEST_ID))
    }

    @Test
    fun `the allow header lists the allowed methods sorted and comma-separated`() {
        val reply = GatewayError.MethodNotAllowed("PUT", setOf("POST", "GET", "DELETE")).toReply(REQUEST_ID)

        assertEquals(mapOf("allow" to "DELETE, GET, POST"), reply.headers)
    }

    @Test
    fun `a 5xx message ends with the request ID`() {
        val reply = GatewayError.Internal.toReply(REQUEST_ID)

        assertTrue(reply.message.contains(REQUEST_ID.toString())) { reply.message }
    }

    @ParameterizedTest
    @ValueSource(ints = [399, 500, 200, 0])
    fun `a rejected request must carry a 4xx status`(status: Int) {
        assertThrows<IllegalArgumentException> { GatewayError.RejectedRequest(status) }
    }

    @ParameterizedTest
    @ValueSource(ints = [400, 409, 499])
    fun `a rejected request accepts every 4xx status`(status: Int) {
        assertEquals(status, GatewayError.RejectedRequest(status).toReply(REQUEST_ID).status)
    }

    @Test
    fun `retry-after rounds up to whole seconds and retry-after-ms keeps the milliseconds`() {
        val reply = ProviderFailure.UpstreamRateLimited(1500.milliseconds).toReply(REQUEST_ID)

        assertEquals(mapOf("retry-after" to "2", "retry-after-ms" to "1500"), reply.headers)
    }

    @Test
    fun `a whole number of seconds is not rounded up`() {
        val reply = ProviderFailure.ProviderUnavailable(7.seconds).toReply(REQUEST_ID)

        assertEquals(mapOf("retry-after" to "7", "retry-after-ms" to "7000"), reply.headers)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("failuresWithoutRetryAfter")
    fun `no retry header is sent when the provider gave no wait`(failure: ProviderFailure) {
        val headers = failure.toReply(REQUEST_ID).headers

        assertTrue(headers.keys.none { it.startsWith("retry-after") }) { headers.toString() }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("serverSideFailures")
    fun `a provider failure answered with a 5xx names the request ID at the end of its message`(
        failure: ProviderFailure,
    ) {
        val reply = failure.toReply(REQUEST_ID)

        assertTrue(reply.status >= 500) { reply.toString() }
        assertTrue(reply.message.endsWith("Include the request ID $REQUEST_ID if you report it.")) { reply.message }
    }

    @ParameterizedTest
    @ValueSource(ints = [399, 401, 404, 429, 500])
    fun `RejectedByProvider accepts only 400, 413 and 422`(status: Int) {
        assertThrows<IllegalArgumentException> { ProviderFailure.RejectedByProvider(status, null, null) }
    }

    @ParameterizedTest
    @ValueSource(ints = [400, 413, 422])
    fun `RejectedByProvider keeps the provider's status`(status: Int) {
        val reply = ProviderFailure.RejectedByProvider(status, null, null).toReply(REQUEST_ID)

        assertEquals(status, reply.status)
        assertEquals("upstream_rejected_request", reply.code)
    }

    companion object {
        private val REQUEST_ID = RequestId(Uuid.parse("01890a5d-ac96-774b-bcce-b302099a8057"))
        private const val INVALID = "invalid_request_error"
        private const val SERVER = "server_error"
        private const val REJECTED = "The provider rejected the request; see the code and param members."
        private const val REPORT = "Include the request ID 01890a5d-ac96-774b-bcce-b302099a8057 if you report it."

        @JvmStatic
        fun rows(): List<Arguments> = ROWS

        @JvmStatic
        fun failuresWithoutRetryAfter(): List<ProviderFailure> =
            listOf(ProviderFailure.UpstreamRateLimited(null), ProviderFailure.ProviderUnavailable(null))

        @JvmStatic
        fun serverSideFailures(): List<ProviderFailure> =
            listOf(
                ProviderFailure.UpstreamAuthFailed,
                ProviderFailure.UpstreamQuotaExhausted,
                ProviderFailure.ProviderUnavailable(null),
                ProviderFailure.UpstreamTimeout,
                ProviderFailure.UpstreamError,
            )

        private val ROWS: List<Arguments> =
            listOf(
                Arguments.of(
                    named(
                        "raised InvalidRequest",
                        GatewayError.InvalidRequest("Probe message.", "probe_code", "probe_param"),
                    ),
                    ErrorReply(400, "Probe message.", INVALID, "probe_param", "probe_code"),
                ),
                Arguments.of(
                    named("unreadable body", GatewayError.InvalidRequest.unreadableBody),
                    ErrorReply(
                        400,
                        "The request body could not be read as JSON of the expected shape.",
                        INVALID,
                        null,
                        "invalid_body",
                    ),
                ),
                Arguments.of(
                    named("missing or mistyped value", GatewayError.InvalidRequest.missingOrMistypedValue),
                    ErrorReply(
                        400,
                        "The request is missing a required value or has a value of the wrong type.",
                        INVALID,
                        null,
                        "invalid_request",
                    ),
                ),
                Arguments.of(
                    named("bad x-client-request-id", GatewayError.InvalidRequest.invalidClientRequestId),
                    ErrorReply(
                        400,
                        "The x-client-request-id header must be one value of 1 to 512 printable ASCII characters.",
                        INVALID,
                        null,
                        "invalid_client_request_id",
                    ),
                ),
                Arguments.of(
                    named("unknown route", GatewayError.UnknownRoute),
                    ErrorReply(404, "Unknown request URL.", INVALID, null, "unknown_url"),
                ),
                Arguments.of(
                    named("method not allowed", GatewayError.MethodNotAllowed("GET", setOf("POST"))),
                    ErrorReply(
                        405,
                        "Method GET is not allowed for this URL.",
                        INVALID,
                        null,
                        "method_not_allowed",
                        mapOf("allow" to "POST"),
                    ),
                ),
                Arguments.of(
                    named("not acceptable", GatewayError.NotAcceptable),
                    ErrorReply(
                        406,
                        "None of the media types in the Accept header can be produced by this endpoint.",
                        INVALID,
                        null,
                        "not_acceptable",
                    ),
                ),
                Arguments.of(
                    named("content too large", GatewayError.ContentTooLarge),
                    ErrorReply(
                        413,
                        "The request body is larger than this endpoint accepts.",
                        INVALID,
                        null,
                        "request_too_large",
                    ),
                ),
                Arguments.of(
                    named("unsupported media type", GatewayError.UnsupportedMediaType),
                    ErrorReply(
                        415,
                        "The request Content-Type is not supported by this endpoint.",
                        INVALID,
                        null,
                        "unsupported_media_type",
                    ),
                ),
                Arguments.of(
                    named("other framework 4xx", GatewayError.RejectedRequest(409)),
                    ErrorReply(409, "The request was rejected with HTTP status 409.", INVALID, null, null),
                ),
                Arguments.of(
                    named("internal", GatewayError.Internal),
                    ErrorReply(
                        500,
                        "The gateway had an internal error. Include the request ID " +
                            "01890a5d-ac96-774b-bcce-b302099a8057 if you report it.",
                        "server_error",
                        null,
                        "internal_error",
                    ),
                ),
                Arguments.of(
                    named("model not found", ProviderFailure.ModelNotFound),
                    ErrorReply(
                        404,
                        "The requested model does not exist or is not available.",
                        INVALID,
                        "model",
                        "model_not_found",
                    ),
                ),
                Arguments.of(
                    named(
                        "rejected by the provider",
                        ProviderFailure.RejectedByProvider(400, "context_length_exceeded", "messages[0].content"),
                    ),
                    ErrorReply(400, REJECTED, INVALID, "messages[0].content", "context_length_exceeded"),
                ),
                Arguments.of(
                    named("rejected without a usable code", ProviderFailure.RejectedByProvider(422, null, null)),
                    ErrorReply(422, REJECTED, INVALID, null, "upstream_rejected_request"),
                ),
                Arguments.of(
                    named(
                        "a member the provider cannot honour",
                        ProviderFailure.UnsupportedByProvider("unsupported_parameter", "seed"),
                    ),
                    ErrorReply(
                        400,
                        "The selected model's provider does not support this request; see the code and param members.",
                        INVALID,
                        "seed",
                        "unsupported_parameter",
                    ),
                ),
                Arguments.of(
                    named("upstream auth failed", ProviderFailure.UpstreamAuthFailed),
                    ErrorReply(
                        502,
                        "The gateway could not authenticate with the provider. $REPORT",
                        SERVER,
                        null,
                        "upstream_auth_failed",
                        mapOf("x-should-retry" to "false"),
                    ),
                ),
                Arguments.of(
                    named("gateway overloaded", GatewayError.Overloaded(7.seconds)),
                    ErrorReply(
                        503,
                        "The gateway is at its limit for work in flight; retry later. $REPORT",
                        SERVER,
                        null,
                        "gateway_overloaded",
                        mapOf("retry-after" to "7", "retry-after-ms" to "7000"),
                    ),
                ),
                Arguments.of(
                    named("no request left", GatewayError.RateLimited(LimitKind.REQUESTS, 5001.milliseconds)),
                    ErrorReply(
                        429,
                        "Your team reached its limit of requests per minute; retry later.",
                        "requests",
                        null,
                        "rate_limit_exceeded",
                        mapOf("retry-after" to "6", "retry-after-ms" to "5001"),
                    ),
                ),
                Arguments.of(
                    named("no token left", GatewayError.RateLimited(LimitKind.TOKENS, 1.milliseconds)),
                    ErrorReply(
                        429,
                        "Your team reached its limit of tokens per minute; retry later.",
                        "tokens",
                        null,
                        "rate_limit_exceeded",
                        mapOf("retry-after" to "1", "retry-after-ms" to "1"),
                    ),
                ),
                Arguments.of(
                    named("upstream quota exhausted", ProviderFailure.UpstreamQuotaExhausted),
                    ErrorReply(
                        503,
                        "The gateway's provider account has no quota left. $REPORT",
                        SERVER,
                        null,
                        "upstream_quota_exhausted",
                        mapOf("x-should-retry" to "false"),
                    ),
                ),
                Arguments.of(
                    named("upstream rate limited", ProviderFailure.UpstreamRateLimited(7.seconds)),
                    ErrorReply(
                        429,
                        "The provider is rate limiting the gateway; retry later.",
                        "rate_limit_error",
                        null,
                        "upstream_rate_limited",
                        mapOf("retry-after" to "7", "retry-after-ms" to "7000"),
                    ),
                ),
                Arguments.of(
                    named("provider unavailable", ProviderFailure.ProviderUnavailable(null)),
                    ErrorReply(
                        503,
                        "The provider cannot be reached or is overloaded. $REPORT",
                        SERVER,
                        null,
                        "provider_unavailable",
                    ),
                ),
                Arguments.of(
                    named("upstream timeout", ProviderFailure.UpstreamTimeout),
                    ErrorReply(504, "The provider did not answer in time. $REPORT", SERVER, null, "upstream_timeout"),
                ),
                Arguments.of(
                    named("upstream error", ProviderFailure.UpstreamError),
                    ErrorReply(
                        502,
                        "The provider returned an error or an unreadable response. $REPORT",
                        SERVER,
                        null,
                        "upstream_error",
                    ),
                ),
                Arguments.of(
                    named("model missing", GatewayError.InvalidRequest.modelRequired),
                    ErrorReply(
                        400,
                        "'model' is required and must be a non-empty string.",
                        INVALID,
                        "model",
                        "invalid_request",
                    ),
                ),
                Arguments.of(
                    named("messages missing", GatewayError.InvalidRequest.messagesRequired),
                    ErrorReply(
                        400,
                        "'messages' is required and must be a non-empty array.",
                        INVALID,
                        "messages",
                        "invalid_request",
                    ),
                ),
                Arguments.of(
                    named("message not an object", GatewayError.InvalidRequest.messageNotObject(2)),
                    ErrorReply(400, "Each message must be a JSON object.", INVALID, "messages[2]", "invalid_request"),
                ),
                Arguments.of(
                    named("role missing", GatewayError.InvalidRequest.roleRequired(0)),
                    ErrorReply(
                        400,
                        "Each message needs a non-empty string 'role'.",
                        INVALID,
                        "messages[0].role",
                        "invalid_request",
                    ),
                ),
                Arguments.of(
                    named("content mistyped", GatewayError.InvalidRequest.contentMistyped(1)),
                    ErrorReply(
                        400,
                        "'content' must be a string, an array or null.",
                        INVALID,
                        "messages[1].content",
                        "invalid_request",
                    ),
                ),
                Arguments.of(
                    named("stream mistyped", GatewayError.InvalidRequest.streamMistyped),
                    ErrorReply(400, "'stream' must be a boolean.", INVALID, "stream", "invalid_request"),
                ),
                Arguments.of(
                    named("stream_options mistyped", GatewayError.InvalidRequest.streamOptionsMistyped),
                    ErrorReply(
                        400,
                        "'stream_options' must be an object.",
                        INVALID,
                        "stream_options",
                        "invalid_request",
                    ),
                ),
                Arguments.of(
                    named("include_usage mistyped", GatewayError.InvalidRequest.includeUsageMistyped),
                    ErrorReply(
                        400,
                        "'include_usage' must be a boolean.",
                        INVALID,
                        "stream_options.include_usage",
                        "invalid_request",
                    ),
                ),
                Arguments.of(
                    named("stream_options without stream", GatewayError.InvalidRequest.streamOptionsNeedStream),
                    ErrorReply(
                        400,
                        "'stream_options' is only allowed when 'stream' is true.",
                        INVALID,
                        "stream_options",
                        "invalid_request",
                    ),
                ),
                Arguments.of(
                    named("missing API key", Unauthenticated.MissingKey),
                    ErrorReply(
                        401,
                        "Missing API key. Send it as Authorization: Bearer <key>.",
                        INVALID,
                        null,
                        "missing_api_key",
                        mapOf("www-authenticate" to "Bearer"),
                    ),
                ),
                Arguments.of(
                    named("invalid API key", Unauthenticated.InvalidKey),
                    ErrorReply(
                        401,
                        "The API key is invalid.",
                        INVALID,
                        null,
                        "invalid_api_key",
                        mapOf("www-authenticate" to "Bearer error=\"invalid_token\""),
                    ),
                ),
                Arguments.of(
                    named("team store unavailable", TeamStoreFailure.Unavailable),
                    ErrorReply(
                        503,
                        "The gateway cannot reach its team store. $REPORT",
                        SERVER,
                        null,
                        "team_store_unavailable",
                    ),
                ),
                Arguments.of(
                    named("price store unavailable", PriceStoreUnavailable),
                    ErrorReply(
                        503,
                        "The gateway cannot reach its price store. $REPORT",
                        SERVER,
                        null,
                        "price_store_unavailable",
                    ),
                ),
                Arguments.of(
                    named("usage ledger unavailable", UsageLedgerUnavailable),
                    ErrorReply(
                        503,
                        "The gateway cannot reach its usage ledger. $REPORT",
                        SERVER,
                        null,
                        "usage_ledger_unavailable",
                    ),
                ),
                Arguments.of(
                    named("response cache unavailable", ResponseCacheUnavailable),
                    ErrorReply(
                        503,
                        "The gateway cannot reach its response cache. $REPORT",
                        SERVER,
                        null,
                        "response_cache_unavailable",
                    ),
                ),
                Arguments.of(
                    named("team not found", TeamStoreFailure.TeamNotFound),
                    ErrorReply(404, "No such team.", INVALID, null, "team_not_found"),
                ),
                Arguments.of(
                    named("key not found", TeamStoreFailure.KeyNotFound),
                    ErrorReply(404, "No such key.", INVALID, null, "key_not_found"),
                ),
                Arguments.of(
                    named("team name taken", TeamStoreFailure.TeamNameTaken),
                    ErrorReply(409, "A team with this name exists.", INVALID, "name", "team_name_taken"),
                ),
                Arguments.of(
                    named("key name taken", TeamStoreFailure.KeyNameTaken),
                    ErrorReply(409, "This team has an active key with this name.", INVALID, "name", "key_name_taken"),
                ),
            )
    }
}
