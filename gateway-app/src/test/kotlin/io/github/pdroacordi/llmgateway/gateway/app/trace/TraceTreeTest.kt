package io.github.pdroacordi.llmgateway.gateway.app.trace

import io.github.pdroacordi.llmgateway.gateway.app.chat.FakeChatModelPort
import io.github.pdroacordi.llmgateway.gateway.app.embedding.FakeEmbeddingModelPort
import io.github.pdroacordi.llmgateway.gateway.app.ratelimit.LimitedTeams
import io.github.pdroacordi.llmgateway.gateway.core.cache.InMemoryResponseCache
import io.github.pdroacordi.llmgateway.gateway.core.chat.ProviderResult
import io.github.pdroacordi.llmgateway.gateway.core.chat.ProviderStreamEvent
import io.github.pdroacordi.llmgateway.gateway.core.error.ProviderFailure
import io.github.pdroacordi.llmgateway.gateway.core.ratelimit.InMemoryRateLimiter
import io.github.pdroacordi.llmgateway.gateway.core.team.InMemoryTeamStore
import io.github.pdroacordi.llmgateway.gateway.core.team.TestKeys
import io.github.pdroacordi.llmgateway.gateway.infra.otel.RecordingTracing
import io.opentelemetry.api.trace.SpanId
import io.opentelemetry.api.trace.SpanKind
import io.opentelemetry.sdk.trace.data.SpanData
import io.opentelemetry.sdk.trace.data.StatusData
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.annotation.Import
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/** The table of OBS-01 section 5: which spans each request gives, with names, kinds, parents and attributes. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(RecordingTracingWiring::class, FakeChatModelPort.Wiring::class, FakeEmbeddingModelPort.Wiring::class)
class TraceTreeTest(
    @LocalServerPort private val port: Int,
    @Autowired private val tracing: RecordingTracing,
    @Autowired private val chat: FakeChatModelPort,
    @Autowired private val embeddings: FakeEmbeddingModelPort,
    @Autowired private val store: InMemoryTeamStore,
    @Autowired private val limiter: InMemoryRateLimiter,
) {
    private val http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()

    @BeforeEach
    fun reset() {
        chat.reset()
        embeddings.reset()
        store.available = true
        limiter.available = true
        tracing.reset()
    }

    /** The spans of one request, the server's first, then in the order they ended. */
    private fun spansOf(
        method: String,
        path: String,
        body: String = "",
        key: String = TestKeys.BEARER,
    ): List<SpanData> {
        val request =
            HttpRequest
                .newBuilder(URI.create("http://127.0.0.1:$port$path"))
                .header("Authorization", key)
                .header("Content-Type", "application/json")
                .method(method, HttpRequest.BodyPublishers.ofString(body))
                .build()
        val response = http.send(request, HttpResponse.BodyHandlers.ofString())
        val requestId = listOf(response.headers().firstValue("x-request-id").orElseThrow())

        fun roots() = tracing.spans.filter { it.facts()["http.response.header.x-request-id"] == requestId }
        // A server span can end after its response has arrived, so one of a setup request can still be on its way too.
        await().atMost(WAIT).until { roots().isNotEmpty() }
        val root = roots().single()
        val stages = tracing.spans.filter { it.traceId == root.traceId && it.spanId != root.spanId }
        assertEquals(SpanKind.SERVER, root.kind)
        assertEquals(response.statusCode().toLong(), root.facts()["http.response.status_code"])
        assertEquals(SpanId.getInvalid(), root.parentSpanId)
        stages.forEach { assertEquals(root.spanId, it.parentSpanId) }
        return listOf(root) + stages
    }

    private fun SpanData.facts(): Map<String, Any> = attributes.asMap().mapKeys { it.key.key }

    private fun List<SpanData>.names(): List<String> = map { it.name }

    @Test
    fun `a chat has the server, auth and chat spans`() {
        val spans = spansOf("POST", CHAT, """{"model":"mock-chat","messages":[$USER]}""")

        assertEquals(listOf("POST $CHAT", "auth", "chat mock-chat"), spans.names())
        assertEquals(listOf(SpanKind.SERVER, SpanKind.INTERNAL, SpanKind.CLIENT), spans.map { it.kind })
        assertEquals(TestKeys.TEAM_ID.toString(), spans[0].facts()["llmgw.team.id"])
        assertEquals(CHAT, spans[0].facts()["http.route"])
        assertEquals(mapOf("llmgw.auth.scope" to "team"), spans[1].facts())
        assertEquals(
            mapOf(
                "gen_ai.operation.name" to "chat",
                "gen_ai.provider.name" to "openai",
                "gen_ai.request.model" to "mock-chat",
                "gen_ai.response.model" to "mock-chat",
                "gen_ai.response.id" to "chatcmpl-fake",
                "gen_ai.response.finish_reasons" to listOf("stop"),
                "gen_ai.usage.input_tokens" to 14L,
                "gen_ai.usage.output_tokens" to 2L,
                "llmgw.deployment.id" to "openai",
            ),
            spans[2].facts(),
        )
        assertTrue(spans.all { it.status == StatusData.unset() })
    }

    @Test
    fun `with the cache on, a miss has one span more, and a hit has it in place of the chat span`(
        @Autowired cache: InMemoryResponseCache,
    ) {
        val teams = LimitedTeams(port)
        val team = teams.team()
        teams.cache(team.id, 60)
        val body = """{"model":"mock-chat","messages":[$USER]}"""

        val miss = spansOf("POST", CHAT, body, "Bearer ${team.key}")
        await().atMost(WAIT).until { cache.keys.any { key -> key.team.toString() == team.id } }
        val hit = spansOf("POST", CHAT, body, "Bearer ${team.key}")

        assertEquals(listOf("POST $CHAT", "auth", "cache_lookup", "chat mock-chat"), miss.names())
        assertEquals(mapOf("llmgw.cache.outcome" to "miss"), miss[2].facts())
        assertEquals(listOf("POST $CHAT", "auth", "cache_lookup"), hit.names())
        assertEquals(mapOf("llmgw.cache.outcome" to "hit", "llmgw.cache.age" to 0L), hit[2].facts())
        assertEquals(SpanKind.INTERNAL, hit[2].kind)
        assertTrue((miss + hit).all { it.status == StatusData.unset() })
    }

    @Test
    fun `a stream has the same spans, and the chat span lasts to its end and holds the time to first chunk`() {
        val spans = spansOf("POST", CHAT, STREAM)

        assertEquals(listOf("POST $CHAT", "auth", "chat mock-chat"), spans.names())
        val facts = spans[2].facts()
        assertEquals(true, facts["gen_ai.request.stream"])
        assertTrue(facts["gen_ai.response.time_to_first_chunk"] as Double in 0.0..5.0) { facts.toString() }
        assertEquals(14L, facts["gen_ai.usage.input_tokens"])
    }

    @Test
    fun `a stream that fails before commit is a 502 on both spans, one after commit is an error on a 200`() {
        chat.streamAnswer = { flowOf(ProviderStreamEvent.Failed(ProviderFailure.UpstreamError)) }
        val before = spansOf("POST", CHAT, STREAM)
        chat.streamAnswer = {
            flowOf(FakeChatModelPort.chunk("Hi"), ProviderStreamEvent.Failed(ProviderFailure.UpstreamError))
        }
        val after = spansOf("POST", CHAT, STREAM)

        assertEquals(502L, before[0].facts()["http.response.status_code"])
        assertEquals(200L, after[0].facts()["http.response.status_code"])
        listOf(before, after).forEach { spans ->
            assertEquals("upstream_error", spans[0].facts()["llmgw.error.code"])
            assertEquals("upstream_error", spans[0].facts()["error.type"])
            assertEquals("upstream_error", spans[2].facts()["error.type"])
            assertEquals(StatusData.error(), spans[0].status)
            assertEquals(StatusData.error(), spans[2].status)
        }
    }

    @Test
    fun `a stream that crashes after commit is an internal_error on both spans`() {
        chat.streamAnswer = {
            flow {
                emit(FakeChatModelPort.chunk("Hi"))
                error("a bug in the flow")
            }
        }

        val spans = spansOf("POST", CHAT, STREAM)

        assertEquals("internal_error", spans[0].facts()["error.type"])
        assertEquals("internal_error", spans[2].facts()["error.type"])
        assertTrue("a bug in the flow" !in spans.toString())
    }

    @Test
    fun `embeddings have the server, auth and embeddings spans`() {
        val spans = spansOf("POST", EMBEDDINGS, """{"model":"mock-embedding","input":"Hi"}""")

        assertEquals(listOf("POST $EMBEDDINGS", "auth", "embeddings mock-embedding"), spans.names())
        assertEquals(
            mapOf(
                "gen_ai.operation.name" to "embeddings",
                "gen_ai.provider.name" to "openai",
                "gen_ai.request.model" to "mock-embedding",
                "gen_ai.response.model" to "mock-embedding",
                "gen_ai.usage.input_tokens" to 2L,
                "llmgw.deployment.id" to "openai",
            ),
            spans[2].facts(),
        )
    }

    @Test
    fun `an admin call has the server and auth spans, the route a template`() {
        val spans = spansOf("GET", "/admin/v1/teams/${TestKeys.TEAM_ID}/keys", key = TestKeys.ADMIN_BEARER)

        assertEquals(listOf("GET /admin/v1/teams/{teamId}/keys", "auth"), spans.names())
        assertEquals(mapOf("llmgw.auth.scope" to "admin"), spans[1].facts())
        assertTrue("llmgw.team.id" !in spans[0].facts())
    }

    @Test
    fun `a refused key has the server and auth spans, neither an error`() {
        val team = spansOf("POST", CHAT, STREAM, key = "Bearer nobody")
        val admin = spansOf("GET", "/admin/v1/teams", key = "Bearer nobody")

        assertEquals(listOf("POST", "auth"), team.names())
        assertEquals(listOf("GET", "auth"), admin.names())
        (team + admin).forEach {
            assertEquals("invalid_api_key", it.facts()["llmgw.error.code"])
            assertEquals(StatusData.unset(), it.status)
        }
    }

    @Test
    fun `an outage of the team store is a 503 on both the server and the auth span`() {
        store.available = false

        val spans = spansOf("POST", CHAT, STREAM)

        assertEquals(listOf("POST", "auth"), spans.names())
        spans.forEach {
            assertEquals("team_store_unavailable", it.facts()["error.type"])
            assertEquals(StatusData.error(), it.status)
        }
    }

    @Test
    fun `an unknown path, a wrong method and a bad body under v1 stop after auth`() {
        val rows =
            listOf(
                Triple("GET", "/v1/nope", "GET"),
                Triple("GET", CHAT, "GET $CHAT"),
                Triple("POST", CHAT, "POST $CHAT"),
            )
        rows.forEach { (method, path, name) ->
            assertEquals(listOf(name, "auth"), spansOf(method, path, "not json").names())
        }
    }

    @Test
    fun `a limited team has a rate_limit span, before the model's or alone when refused, none of them an error`() {
        val key = "Bearer ${LimitedTeams(port).team(requests = 1).key}"
        val allowed = spansOf("POST", CHAT, STREAM, key)
        val refused = spansOf("POST", CHAT, STREAM, key)
        limiter.available = false
        val unchecked = spansOf("POST", CHAT, STREAM, key)

        assertEquals(listOf("POST $CHAT", "auth", "rate_limit", "chat mock-chat"), allowed.names())
        assertEquals(mapOf("llmgw.rate_limit.outcome" to "allowed"), allowed[2].facts())
        assertEquals(listOf("POST", "auth", "rate_limit"), refused.names())
        assertEquals(
            mapOf(
                "llmgw.rate_limit.outcome" to "refused",
                "llmgw.rate_limit.kind" to "requests",
                "llmgw.error.code" to "rate_limit_exceeded",
            ),
            refused[2].facts(),
        )
        assertEquals("rate_limit_exceeded", refused[0].facts()["llmgw.error.code"])
        assertEquals(mapOf("llmgw.rate_limit.outcome" to "unchecked"), unchecked[2].facts())
        (allowed + refused + unchecked).forEach { assertEquals(StatusData.unset(), it.status) }
    }

    @Test
    fun `an unknown path outside the scopes has only the server span`() {
        assertEquals(listOf("GET"), spansOf("GET", "/nope").names())
    }

    @Test
    fun `a model with no adapter keeps its span, and names the model nowhere`() {
        chat.answer = { ProviderResult.Failed(ProviderFailure.ModelNotFound) }

        val spans = spansOf("POST", CHAT, """{"model":"canary-model","messages":[$USER]}""")

        assertEquals(listOf("POST $CHAT", "auth", "chat"), spans.names())
        assertEquals("model_not_found", spans[2].facts()["error.type"])
        assertTrue("canary-model" !in spans.toString())
    }

    private companion object {
        const val CHAT = "/v1/chat/completions"
        const val EMBEDDINGS = "/v1/embeddings"
        const val USER = """{"role":"user","content":"Hi"}"""
        const val STREAM = """{"model":"mock-chat","messages":[$USER],"stream":true}"""
        val WAIT: Duration = Duration.ofSeconds(5)
    }
}
