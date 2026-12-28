package io.github.pdroacordi.llmgateway.gateway.app.trace

import io.github.pdroacordi.llmgateway.gateway.app.ProbeController
import io.github.pdroacordi.llmgateway.gateway.app.chat.FakeChatModelPort
import io.github.pdroacordi.llmgateway.gateway.app.embedding.FakeEmbeddingModelPort
import io.github.pdroacordi.llmgateway.gateway.core.chat.AssistantMessage
import io.github.pdroacordi.llmgateway.gateway.core.chat.ChatChoice
import io.github.pdroacordi.llmgateway.gateway.core.chat.ChatChunk
import io.github.pdroacordi.llmgateway.gateway.core.chat.ChatCompletion
import io.github.pdroacordi.llmgateway.gateway.core.chat.ChunkChoice
import io.github.pdroacordi.llmgateway.gateway.core.chat.ChunkDelta
import io.github.pdroacordi.llmgateway.gateway.core.chat.FinishReason
import io.github.pdroacordi.llmgateway.gateway.core.chat.ModelName
import io.github.pdroacordi.llmgateway.gateway.core.chat.ProviderResult
import io.github.pdroacordi.llmgateway.gateway.core.chat.ProviderStreamEvent
import io.github.pdroacordi.llmgateway.gateway.core.error.ProviderFailure
import io.github.pdroacordi.llmgateway.gateway.core.json.JsonValue
import io.github.pdroacordi.llmgateway.gateway.core.team.TestKeys
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.annotation.Import
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse

/** Sends canaries through a gateway that exports, and searches the bytes it POSTs (ADR-OBS-01-007). */
class CanaryClient(
    private val port: Int,
    private val receiver: OtlpReceiver,
) {
    private val http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()

    fun send(
        method: String,
        uri: String,
        body: String = "",
        vararg headers: String,
    ): HttpResponse<String> {
        val request =
            HttpRequest
                .newBuilder(URI.create("http://127.0.0.1:$port$uri"))
                .method(method, HttpRequest.BodyPublishers.ofString(body))
                .header("Content-Type", "application/json")
        if (headers.isNotEmpty()) request.headers(*headers)
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString())
    }

    /** The request ID is found first, so an export that never happened cannot pass. */
    fun exportOf(response: HttpResponse<*>): String {
        val requestId = response.headers().firstValue("x-request-id").orElseThrow()
        receiver.awaitText(requestId)
        return receiver.text()
    }
}

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(ProbeController::class, FakeChatModelPort.Wiring::class, FakeEmbeddingModelPort.Wiring::class)
class SpanNoLeakTest(
    @LocalServerPort port: Int,
    @Autowired private val provider: FakeChatModelPort,
    @Autowired private val embeddings: FakeEmbeddingModelPort,
) {
    private val client = CanaryClient(port, RECEIVER)

    @BeforeEach
    fun reset() {
        provider.reset()
        embeddings.reset()
    }

    private fun post(
        path: String,
        body: String,
        key: String = TestKeys.BEARER,
    ): HttpResponse<String> =
        client.send(
            "POST",
            path,
            body,
            "Authorization",
            key,
            "x-client-request-id",
            "canary-client-request-id",
            "User-Agent",
            "canary-user-agent",
            "tracestate",
            "canary=tracestate",
            "baggage",
            "canary=baggage",
        )

    private fun assertNoCanary(response: HttpResponse<*>) {
        val export = client.exportOf(response)
        assertFalse(Regex("canary", RegexOption.IGNORE_CASE).containsMatchIn(export)) { export }
        listOf(TestKeys.TEAM_KEY, TestKeys.TEAM_KEY.take(HINT), TestKeys.ADMIN_KEY).forEach {
            assertFalse(it in export) { "a key in the export" }
        }
    }

    @Test
    fun `a chat keeps the prompt, the completion and the tool arguments`() {
        val arguments = JsonValue.Object(mapOf("tool_calls" to JsonValue.Text("canary-tool-arguments")))
        provider.answer = {
            ProviderResult.Completed(
                ChatCompletion(
                    "chatcmpl-1",
                    1,
                    ModelName("mock-chat"),
                    listOf(ChatChoice(0, AssistantMessage("canary-completion", arguments), FinishReason("stop"))),
                    JsonValue.Object(mapOf("system_fingerprint" to JsonValue.Text("canary-extra"))),
                ),
                null,
            )
        }

        val response = post(CHAT, chat("mock-chat", stream = false))

        assertTrue("canary-completion" in response.body()) { response.body() }
        assertNoCanary(response)
    }

    @Test
    fun `a stream keeps the prompt and the completion, whether it completes or crashes`() {
        provider.streamAnswer = { flowOf(FakeChatModelPort.chunk("canary-completion"), ProviderStreamEvent.Completed) }
        val completed = post(CHAT, chat("mock-chat", stream = true))
        provider.streamAnswer = {
            flow {
                emit(FakeChatModelPort.chunk("canary-completion"))
                error("canary-exception-message")
            }
        }
        val crashed = post(CHAT, chat("mock-chat", stream = true))

        assertTrue("canary-completion" in completed.body()) { completed.body() }
        assertNoCanary(completed)
        assertNoCanary(crashed)
    }

    @Test
    fun `an ID, a model and a reason that a provider fills with text are replaced`() {
        val choice = ChunkChoice(0, ChunkDelta("Hi"), FinishReason("a canary reason"))
        val chunk = ChatChunk("sk-canary-id", 1, ModelName("a canary model"), listOf(choice))
        provider.streamAnswer = { flowOf(ProviderStreamEvent.Chunk(chunk), ProviderStreamEvent.Completed) }

        val response = post(CHAT, chat("mock-chat", stream = true))

        assertNoCanary(response)
        assertTrue("_other" in RECEIVER.text())
    }

    @ParameterizedTest
    @ValueSource(strings = ["sk-canary-key", "openai/sk-canary-key", "llmgw_canary", "canary with spaces"])
    fun `a key or free text in model is replaced`(model: String) {
        assertNoCanary(post(CHAT, chat(model, stream = false)))
        assertNoCanary(post(CHAT, chat(model, stream = true)))
        assertNoCanary(post("/v1/embeddings", """{"model":"$model","input":"canary-input"}"""))
    }

    @Test
    fun `a model that no provider knows is left out, whatever its shape`() {
        provider.answer = { ProviderResult.Failed(ProviderFailure.ModelNotFound) }

        assertNoCanary(post(CHAT, chat("canary-model", stream = false)))
    }

    @Test
    fun `a refused key, a body that is not JSON and a bug's message are not recorded`() {
        val refused = post(CHAT, chat("mock-chat", stream = false), "Bearer canary-key")
        val unreadable = post(CHAT, "canary-body")
        val bug = client.send("GET", "/test-probe/boom")

        assertEquals(listOf(401, 400, 500), listOf(refused, unreadable, bug).map { it.statusCode() })
        listOf(refused, unreadable, bug).forEach(::assertNoCanary)
        assertFalse(ProbeController.SECRET in RECEIVER.text())
    }

    @Test
    fun `the admin key and a refused one stay out, and the first was accepted`() {
        val accepted = client.send("GET", TEAMS, "", "Authorization", TestKeys.ADMIN_BEARER)
        val refused = client.send("GET", TEAMS, "", "Authorization", "Bearer canary-admin-key")

        assertEquals(listOf(200, 401), listOf(accepted, refused).map { it.statusCode() })
        listOf(accepted, refused).forEach(::assertNoCanary)
    }

    private fun chat(
        model: String,
        stream: Boolean,
    ): String =
        """{"model":"$model","messages":[{"role":"user","content":"canary-prompt"}],"user":"canary-user",""" +
            """"stream":$stream}"""

    companion object {
        private const val CHAT = "/v1/chat/completions"
        private const val TEAMS = "/admin/v1/teams"

        // Characters of a key that the admin API shows as its hint.
        private const val HINT = 12
        private val RECEIVER = OtlpReceiver()

        @JvmStatic
        @DynamicPropertySource
        fun tracing(registry: DynamicPropertyRegistry) = registry.add("llmgw.tracing.otlp-endpoint", RECEIVER::endpoint)

        @JvmStatic
        @AfterAll
        fun stop() = RECEIVER.close()
    }
}

/** The cases of `PathNoLeakTest`, on spans: a key pasted into a URL stays out of what leaves the process. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class PathSpanNoLeakTest(
    @LocalServerPort port: Int,
) {
    private val client = CanaryClient(port, RECEIVER)

    @ParameterizedTest(name = "{0} {1} gives {3}")
    @MethodSource("requests")
    fun `a key-shaped path segment is not in the export`(
        method: String,
        uri: String,
        authorization: String?,
        status: Int,
    ) {
        val headers = authorization?.let { arrayOf("Authorization", it) }.orEmpty()

        val response = client.send(method, uri, "", *headers)

        assertEquals(status, response.statusCode())
        val export = client.exportOf(response)
        assertFalse("pathCanary" in export) { export }
        assertTrue("http.response.status_code" in export)
    }

    // The decorator ignores a matrix parameter, as AuthWebFilter does: the path is under /actuator, so it has no span.
    @Test
    fun `a key pasted after actuator has no span to be in`() {
        assertEquals(404, client.send("GET", "/actuator;k=$TOKEN").statusCode())

        val export = client.exportOf(client.send("GET", "/nope"))
        assertFalse("pathCanary" in export) { export }
    }

    companion object {
        private val RECEIVER = OtlpReceiver()

        // The shape of a key, and not a key.
        private val TOKEN = "llmgw_" + "pathCanary-_".repeat(4).take(43)

        @JvmStatic
        fun requests(): List<Arguments> =
            listOf(
                Arguments.of("GET", "/nope/$TOKEN", null, 404),
                Arguments.of("POST", "/nope/$TOKEN", null, 404),
                Arguments.of("GET", "/nope?access_token=$TOKEN", null, 404),
                Arguments.of("GET", "/nope;key=$TOKEN", null, 404),
                Arguments.of("GET", "/v1/$TOKEN", null, 401),
                Arguments.of("GET", "/v1/$TOKEN", TestKeys.BEARER, 404),
                Arguments.of("GET", "/v1/chat/completions/$TOKEN", TestKeys.BEARER, 404),
                Arguments.of("GET", "/v1/chat/completions;key=$TOKEN", TestKeys.BEARER, 405),
                Arguments.of("GET", "/v1/chat/completions?key=$TOKEN", TestKeys.BEARER, 405),
                Arguments.of("GET", "/admin/v1/$TOKEN", TestKeys.ADMIN_BEARER, 404),
                Arguments.of("DELETE", "/admin/v1/teams;key=$TOKEN", TestKeys.ADMIN_BEARER, 405),
            )

        @JvmStatic
        @DynamicPropertySource
        fun tracing(registry: DynamicPropertyRegistry) = registry.add("llmgw.tracing.otlp-endpoint", RECEIVER::endpoint)

        @JvmStatic
        @AfterAll
        fun stop() = RECEIVER.close()
    }
}
