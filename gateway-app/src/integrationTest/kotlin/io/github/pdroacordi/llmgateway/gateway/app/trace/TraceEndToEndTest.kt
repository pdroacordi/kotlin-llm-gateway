package io.github.pdroacordi.llmgateway.gateway.app.trace

import io.github.pdroacordi.llmgateway.gateway.app.chat.AnthropicBackedTest
import io.github.pdroacordi.llmgateway.gateway.infra.otel.RecordingTracing
import io.opentelemetry.api.trace.SpanKind
import io.opentelemetry.api.trace.StatusCode
import io.opentelemetry.sdk.trace.data.SpanData
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import tools.jackson.databind.JsonNode
import java.net.Socket

/** The spans of both real adapters against the mock: what a trace says is what the provider reported. */
@Import(RecordingTracingWiring::class)
class TraceEndToEndTest(
    @Autowired private val tracing: RecordingTracing,
) : AnthropicBackedTest() {
    @BeforeEach
    fun resetSpans() = tracing.reset()

    private fun SpanData.facts(): Map<String, Any> = attributes.asMap().mapKeys { it.key.key }

    private fun server(): SpanData {
        eventually { tracing.spans.any { it.kind == SpanKind.SERVER } }
        return tracing.spans.single { it.kind == SpanKind.SERVER }
    }

    private fun modelCall(): SpanData = tracing.spans.single { it.kind == SpanKind.CLIENT }

    private fun assertMatches(
        span: SpanData,
        id: JsonNode,
        reason: JsonNode,
        usage: JsonNode,
    ) {
        val facts = span.facts()
        assertEquals(id.stringValue(), facts["gen_ai.response.id"])
        assertEquals(listOf(reason.stringValue()), facts["gen_ai.response.finish_reasons"])
        assertEquals(usage.get("prompt_tokens").longValue(), facts["gen_ai.usage.input_tokens"])
        assertEquals(usage.get("completion_tokens").longValue(), facts["gen_ai.usage.output_tokens"])
        assertFalse("llmgw.usage.estimated" in facts)
    }

    @ParameterizedTest
    @ValueSource(strings = [MODEL, CLAUDE])
    fun `a chat span has the ID, the reason and the tokens of the reply`(model: String) {
        val reply = answer(MINIMAL.replace(MODEL, model))

        assertEquals(listOf(reply.requestId), server().facts()["http.response.header.x-request-id"])
        val span = modelCall()
        assertEquals("chat $model", span.name)
        assertEquals(if (model == CLAUDE) "anthropic" else "openai", span.facts()["gen_ai.provider.name"])
        assertMatches(span, reply.body.at("/id"), reply.body.at("/choices/0/finish_reason"), reply.body.at("/usage"))
        assertEquals(1, journalOf(reply.requestId).size)
    }

    @ParameterizedTest
    @ValueSource(strings = [MODEL, CLAUDE])
    fun `a stream's chat span has the ID, the reason and the tokens of its chunks`(model: String) {
        val stream = rawStream(asking().replace(MODEL, model))

        server()
        val chunks = stream.chunks()
        val reason = chunks.map { it.at("/choices/0/finish_reason") }.single { it.isString }
        val usage = chunks.map { it.path("usage") }.single { it.isObject }
        assertMatches(modelCall(), chunks.first().get("id"), reason, usage)
        assertEquals(true, modelCall().facts()["gen_ai.request.stream"])
        assertTrue("gen_ai.response.time_to_first_chunk" in modelCall().facts())
    }

    @Test
    fun `an embeddings span has the tokens of the reply`() {
        val body =
            gateway
                .post()
                .uri("/v1/embeddings")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue("""{"model":"mock-embedding","input":"Hi there"}""".encodeToByteArray())
                .exchange()
                .expectStatus()
                .isOk
                .expectBody(ByteArray::class.java)
                .returnResult()
                .responseBody

        server()
        val span = modelCall()
        assertEquals("embeddings mock-embedding", span.name)
        assertEquals(
            json.readTree(checkNotNull(body)).at("/usage/prompt_tokens").longValue(),
            span.facts()["gen_ai.usage.input_tokens"],
        )
    }

    @Test
    fun `a client that leaves gives a cancelled chat span, not an error`() {
        val words = "word ".repeat(WORDS)
        scenario("""{"otherwise":{"latency":{"perTokenMs":50},"content":{"mode":"fixed","text":"$words"}}}""")

        Socket("127.0.0.1", port).use { socket ->
            socket.soTimeout = SOCKET_TIMEOUT_MS
            socket.getOutputStream().write(rawRequest().encodeToByteArray())
            val seen = StringBuilder()
            while ("data: " !in seen) seen.append(socket.getInputStream().read().toChar())
        }

        eventually { tracing.spans.any { it.kind == SpanKind.CLIENT } }
        assertEquals(true, modelCall().facts()["llmgw.cancelled"])
        assertEquals(StatusCode.UNSET, modelCall().status.statusCode)
        assertEquals(200L, server().facts()["http.response.status_code"])
    }

    @Test
    fun `a member the Anthropic adapter refuses has a chat span and no upstream call`() {
        val refused = CLAUDE_MINIMAL.dropLast(1) + ""","seed":1}"""

        val result = chat(refused).expectBody().returnResult()

        assertEquals(400, result.status.value())
        assertEquals("unsupported_parameter", server().facts()["llmgw.error.code"])
        assertEquals("unsupported_parameter", modelCall().facts()["error.type"])
        assertTrue(journal().isEmpty())
    }

    @ParameterizedTest
    @ValueSource(strings = [MODEL, CLAUDE])
    fun `no trace header reaches a provider, the client's or ours`(model: String) {
        val sent = mapOf("traceparent" to "00-$CALLER-b7ad6b7169203331-01", "tracestate" to "a=b", "baggage" to "c=d")

        chat(MINIMAL.replace(MODEL, model), sent).expectStatus().isOk

        val headers = journal().single().at("/headers")
        assertFalse(headers.isEmpty)
        val relayed = headers.propertyNames().filter { it.lowercase() in sent || it.lowercase().startsWith("b3") }
        assertEquals(emptyList<String>(), relayed)
        assertNotEquals(CALLER, server().traceId)
    }

    private companion object {
        const val WORDS = 200
        const val CALLER = "0af7651916cd43dd8448eb211c80319c"
    }
}
