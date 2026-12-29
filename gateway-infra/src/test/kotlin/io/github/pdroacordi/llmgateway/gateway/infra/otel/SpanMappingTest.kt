package io.github.pdroacordi.llmgateway.gateway.infra.otel

import io.github.pdroacordi.llmgateway.gateway.core.cache.CacheFinding
import io.github.pdroacordi.llmgateway.gateway.core.cache.CacheOutcome
import io.github.pdroacordi.llmgateway.gateway.core.chat.Deployment
import io.github.pdroacordi.llmgateway.gateway.core.chat.DeploymentId
import io.github.pdroacordi.llmgateway.gateway.core.chat.FinishReason
import io.github.pdroacordi.llmgateway.gateway.core.chat.ModelName
import io.github.pdroacordi.llmgateway.gateway.core.chat.ProviderId
import io.github.pdroacordi.llmgateway.gateway.core.chat.TokenCount
import io.github.pdroacordi.llmgateway.gateway.core.chat.Usage
import io.github.pdroacordi.llmgateway.gateway.core.error.GatewayError
import io.github.pdroacordi.llmgateway.gateway.core.ratelimit.Admission
import io.github.pdroacordi.llmgateway.gateway.core.ratelimit.LimitKind
import io.github.pdroacordi.llmgateway.gateway.core.request.RequestId
import io.github.pdroacordi.llmgateway.gateway.core.team.TestKeys
import io.github.pdroacordi.llmgateway.gateway.core.trace.AuthScope
import io.github.pdroacordi.llmgateway.gateway.core.trace.Ending
import io.github.pdroacordi.llmgateway.gateway.core.trace.Generation
import io.github.pdroacordi.llmgateway.gateway.core.trace.ServerResult
import io.github.pdroacordi.llmgateway.gateway.core.trace.Stage
import io.github.pdroacordi.llmgateway.gateway.core.trace.StageResult
import io.github.pdroacordi.llmgateway.gateway.core.trace.toEnding
import io.opentelemetry.api.trace.SpanKind
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.MethodSource
import org.junit.jupiter.params.provider.ValueSource
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

/** The whole attribute map every time, so an attribute nobody meant to add fails. */
class SpanMappingTest {
    private fun SpanFacts.map(): Map<String, Any> = attributes.asMap().mapKeys { it.key.key }

    private fun assertFacts(
        name: String,
        attributes: Map<String, Any>,
        failed: Boolean,
        actual: SpanFacts,
    ) {
        assertEquals(name, actual.name)
        assertEquals(attributes, actual.map())
        assertEquals(failed, actual.failed)
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("authentications")
    fun `authentication`(
        scope: AuthScope,
        ending: Ending,
        expected: Map<String, Any>,
        failed: Boolean,
    ) {
        val stage = Stage.Authentication(scope)

        assertEquals(SpanKind.INTERNAL, SpanMapping.kind(stage))
        assertFacts("auth", expected, failed, SpanMapping.stage(stage, StageResult(ending)))
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("admissions")
    fun `the rate limit`(
        result: StageResult,
        expected: Map<String, Any>,
        failed: Boolean,
    ) {
        assertEquals(SpanKind.INTERNAL, SpanMapping.kind(Stage.RateLimit))
        assertEquals("rate_limit", SpanMapping.stageName(Stage.RateLimit))
        assertFacts("rate_limit", expected, failed, SpanMapping.stage(Stage.RateLimit, result))
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("modelCallEndings")
    fun `the ending of a model call, for a chat and for embeddings`(
        ending: Ending,
        expected: Map<String, Any>,
        failed: Boolean,
    ) {
        val chat = Stage.Chat(DEPLOYMENT, stream = false)
        val embeddings = Stage.Embeddings(DEPLOYMENT)

        assertEquals(SpanKind.CLIENT, SpanMapping.kind(chat))
        assertEquals(SpanKind.CLIENT, SpanMapping.kind(embeddings))
        assertFacts("chat gpt-4o", CALL + expected, failed, SpanMapping.stage(chat, StageResult(ending)))
        assertFacts(
            "embeddings gpt-4o",
            CALL + ("gen_ai.operation.name" to "embeddings") + expected,
            failed,
            SpanMapping.stage(embeddings, StageResult(ending)),
        )
    }

    @Test
    fun `a stream with everything a provider can report`() {
        val generation =
            Generation(
                "chatcmpl-1",
                ModelName("gpt-4o-2024-08-06"),
                listOf(FinishReason("stop"), null),
                Usage(TokenCount(14), TokenCount(2), TokenCount(8)),
                250.milliseconds,
            )

        assertFacts(
            "chat gpt-4o",
            CALL +
                mapOf(
                    "gen_ai.request.stream" to true,
                    "gen_ai.response.id" to "chatcmpl-1",
                    "gen_ai.response.model" to "gpt-4o-2024-08-06",
                    "gen_ai.response.finish_reasons" to listOf("stop", "error"),
                    "gen_ai.response.time_to_first_chunk" to 0.25,
                    "gen_ai.usage.input_tokens" to 14L,
                    "gen_ai.usage.output_tokens" to 2L,
                    "gen_ai.usage.cache_read.input_tokens" to 8L,
                ),
            false,
            SpanMapping.stage(Stage.Chat(DEPLOYMENT, stream = true), StageResult(Ending.Passed, generation)),
        )
    }

    @Test
    fun `an estimate is flagged, and a cache read of 0 or an unknown fact is left out`() {
        val usage = Usage(TokenCount(14), TokenCount(2), TokenCount(0), estimated = true)
        val generation = Generation(null, null, emptyList(), usage)

        assertFacts(
            "chat gpt-4o",
            CALL +
                mapOf(
                    "gen_ai.usage.input_tokens" to 14L,
                    "gen_ai.usage.output_tokens" to 2L,
                    "llmgw.usage.estimated" to true,
                ),
            false,
            SpanMapping.stage(Stage.Chat(DEPLOYMENT, stream = false), StageResult(Ending.Passed, generation)),
        )
    }

    @Test
    fun `embeddings report no output tokens, ID or reasons`() {
        val generation = Generation(null, ModelName("m"), emptyList(), Usage(TokenCount(3), TokenCount(0)))

        assertFacts(
            "embeddings gpt-4o",
            CALL +
                mapOf(
                    "gen_ai.operation.name" to "embeddings",
                    "gen_ai.response.model" to "m",
                    "gen_ai.usage.input_tokens" to 3L,
                ),
            false,
            SpanMapping.stage(Stage.Embeddings(DEPLOYMENT), StageResult(Ending.Passed, generation)),
        )
    }

    @Test
    fun `a model no provider knows is on neither the name nor an attribute`() {
        val stage = Stage.Chat(DEPLOYMENT, stream = false)

        assertFacts(
            "chat",
            CALL - "gen_ai.request.model" + ("error.type" to "model_not_found"),
            true,
            SpanMapping.stage(stage, StageResult(Ending.Failed(404, "model_not_found"))),
        )
    }

    @Test
    fun `every string of a client or a provider goes through SafeLabel`() {
        val odd = "sk-canary key"
        val generation = Generation(odd, ModelName(odd), listOf(FinishReason(odd)), null)
        val stage = Stage.Chat(DEPLOYMENT.copy(model = ModelName(odd)), stream = false)

        val facts = SpanMapping.stage(stage, StageResult(Ending.Failed(400, odd), generation))

        assertEquals("chat _other", facts.name)
        assertFalse("canary" in facts.toString()) { facts.toString() }
    }

    @ParameterizedTest
    @CsvSource("HIT, hit", "MISS, miss", "EXPIRED, expired", "CORRUPT, corrupt", "UNAVAILABLE, unavailable")
    fun `a cache lookup says what it found, and never fails`(
        outcome: CacheOutcome,
        label: String,
    ) {
        val age = if (outcome == CacheOutcome.HIT) 90.7.seconds else null
        val facts = SpanMapping.stage(Stage.CacheLookup, StageResult(Ending.Passed, cache = CacheFinding(outcome, age)))

        val expected = mapOf<String, Any>("llmgw.cache.outcome" to label)
        assertFacts(
            "cache_lookup",
            if (age == null) expected else expected + ("llmgw.cache.age" to 90L),
            false,
            facts,
        )
        assertEquals(SpanKind.INTERNAL, SpanMapping.kind(Stage.CacheLookup))
        assertEquals("cache_lookup", SpanMapping.stageName(Stage.CacheLookup))
    }

    @Test
    fun `a cache lookup that was left or broke says only that`() {
        assertFacts(
            "cache_lookup",
            mapOf("llmgw.cancelled" to true),
            false,
            SpanMapping.stage(Stage.CacheLookup, StageResult(Ending.Cancelled)),
        )
        assertFacts(
            "cache_lookup",
            mapOf("llmgw.error.code" to "internal_error", "error.type" to "internal_error"),
            true,
            SpanMapping.stage(Stage.CacheLookup, StageResult(Ending.Crashed)),
        )
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("servers")
    fun `the server span`(
        result: ServerResult,
        name: String,
        expected: Map<String, Any>,
        failed: Boolean,
    ) {
        val method = mapOf("http.request.method" to "POST", "url.scheme" to "http")

        assertFacts(name, method + expected, failed, SpanMapping.server("POST", "http", result))
    }

    @Test
    fun `an unknown method and scheme are never recorded`() {
        val facts = SpanMapping.server("CANARY", "canary", NOTHING)

        assertFacts("HTTP", mapOf("http.request.method" to "_OTHER"), false, facts)
        assertEquals("HTTP", SpanMapping.serverName("CANARY"))
    }

    @ParameterizedTest
    @ValueSource(strings = ["https", "HTTPS"])
    fun `a scheme is lowercase`(scheme: String) {
        assertEquals("https", SpanMapping.server("GET", scheme, NOTHING).map()["url.scheme"])
    }

    private companion object {
        val DEPLOYMENT = Deployment(DeploymentId("openai-1"), ProviderId("openai"), ModelName("gpt-4o"))
        val NOTHING = ServerResult(null, null, null, null, null, disconnected = false)
        const val REQUEST_ID = "01890a5d-ac96-774b-bcce-b302099a8057"
        val CALL =
            mapOf(
                "gen_ai.operation.name" to "chat",
                "gen_ai.provider.name" to "openai",
                "gen_ai.request.model" to "gpt-4o",
                "llmgw.deployment.id" to "openai-1",
            )

        @JvmStatic
        fun authentications(): List<Arguments> {
            val team = mapOf("llmgw.auth.scope" to "team")
            val admin = mapOf("llmgw.auth.scope" to "admin")
            return listOf(
                Arguments.of(AuthScope.TEAM, Ending.Passed, team, false),
                Arguments.of(AuthScope.ADMIN, Ending.Passed, admin, false),
                Arguments.of(
                    AuthScope.ADMIN,
                    Ending.Failed(401, "invalid_api_key"),
                    admin + ("llmgw.error.code" to "invalid_api_key"),
                    false,
                ),
                Arguments.of(
                    AuthScope.TEAM,
                    Ending.Failed(503, "team_store_unavailable"),
                    team +
                        mapOf("llmgw.error.code" to "team_store_unavailable", "error.type" to "team_store_unavailable"),
                    true,
                ),
                Arguments.of(AuthScope.TEAM, Ending.Cancelled, team + ("llmgw.cancelled" to true), false),
                Arguments.of(
                    AuthScope.TEAM,
                    Ending.Crashed,
                    team + mapOf("llmgw.error.code" to "internal_error", "error.type" to "internal_error"),
                    true,
                ),
            )
        }

        private fun refused(by: LimitKind): StageResult =
            StageResult(
                GatewayError.RateLimited(by, 1.seconds).toEnding(),
                admission = Admission.Refused(by, 1.seconds, null, null),
            )

        private fun refusal(kind: String): Map<String, Any> =
            mapOf(
                "llmgw.rate_limit.outcome" to "refused",
                "llmgw.rate_limit.kind" to kind,
                "llmgw.error.code" to "rate_limit_exceeded",
            )

        @JvmStatic
        fun admissions(): List<Arguments> =
            listOf(
                Arguments.of(
                    StageResult(Ending.Passed, admission = Admission.Admitted(null, null)),
                    mapOf("llmgw.rate_limit.outcome" to "allowed"),
                    false,
                ),
                Arguments.of(refused(LimitKind.REQUESTS), refusal("requests"), false),
                Arguments.of(refused(LimitKind.TOKENS), refusal("tokens"), false),
                Arguments.of(
                    StageResult(Ending.Passed, admission = Admission.Unchecked),
                    mapOf("llmgw.rate_limit.outcome" to "unchecked"),
                    false,
                ),
                Arguments.of(
                    StageResult(Ending.Passed, admission = Admission.Unlimited),
                    emptyMap<String, Any>(),
                    false,
                ),
                Arguments.of(StageResult(Ending.Cancelled), mapOf("llmgw.cancelled" to true), false),
                Arguments.of(
                    StageResult(Ending.Crashed),
                    mapOf("llmgw.error.code" to "internal_error", "error.type" to "internal_error"),
                    true,
                ),
            )

        @JvmStatic
        fun modelCallEndings(): List<Arguments> =
            listOf(
                Arguments.of(Ending.Passed, emptyMap<String, Any>(), false),
                Arguments.of(Ending.Failed(400, "context_length"), mapOf("error.type" to "context_length"), true),
                Arguments.of(Ending.Failed(504, "upstream_timeout"), mapOf("error.type" to "upstream_timeout"), true),
                Arguments.of(Ending.Cancelled, mapOf("llmgw.cancelled" to true), false),
                Arguments.of(Ending.Crashed, mapOf("error.type" to "internal_error"), true),
            )

        @JvmStatic
        fun servers(): List<Arguments> {
            val route = "/v1/chat/completions"
            val ok = NOTHING.copy(status = 200, route = route)
            val okFacts = mapOf("http.route" to route, "http.response.status_code" to 200L)
            val named = "POST $route"
            return listOf(
                Arguments.of(NOTHING, "POST", emptyMap<String, Any>(), false),
                Arguments.of(
                    ok.copy(requestId = RequestId(Uuid.parse(REQUEST_ID)), team = TestKeys.TEAM_ID),
                    named,
                    okFacts +
                        mapOf(
                            "http.response.header.x-request-id" to listOf(REQUEST_ID),
                            "llmgw.team.id" to TestKeys.TEAM_ID.toString(),
                        ),
                    false,
                ),
                Arguments.of(
                    NOTHING.copy(status = 404, errorCode = "unknown_url"),
                    "POST",
                    mapOf("http.response.status_code" to 404L, "llmgw.error.code" to "unknown_url"),
                    false,
                ),
                Arguments.of(
                    ok.copy(status = 503, errorCode = "provider_unavailable"),
                    named,
                    okFacts +
                        mapOf(
                            "http.response.status_code" to 503L,
                            "llmgw.error.code" to "provider_unavailable",
                            "error.type" to "provider_unavailable",
                        ),
                    true,
                ),
                Arguments.of(
                    ok.copy(status = 500),
                    named,
                    okFacts + mapOf("http.response.status_code" to 500L, "error.type" to "500"),
                    true,
                ),
                // A stream that failed after commit.
                Arguments.of(
                    ok.copy(errorCode = "upstream_error"),
                    named,
                    okFacts + mapOf("llmgw.error.code" to "upstream_error", "error.type" to "upstream_error"),
                    true,
                ),
                Arguments.of(
                    ok.copy(disconnected = true),
                    named,
                    okFacts + ("llmgw.client.disconnected" to true),
                    false,
                ),
            )
        }
    }
}
