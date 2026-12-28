package io.github.pdroacordi.llmgateway.gateway.app.trace

import io.github.pdroacordi.llmgateway.gateway.app.chat.FakeChatModelPort
import io.github.pdroacordi.llmgateway.gateway.app.embedding.FakeEmbeddingModelPort
import io.github.pdroacordi.llmgateway.gateway.core.chat.ProviderStreamEvent
import io.github.pdroacordi.llmgateway.gateway.core.team.TestKeys
import io.github.pdroacordi.llmgateway.gateway.infra.otel.RecordingTracing
import io.opentelemetry.api.trace.SpanKind
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.reactor.awaitSingle
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.web.reactive.function.client.WebClient
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import java.time.Duration

/**
 * The loads of `BlockHoundIntegrationTest` with every span recorded, batched and refused by a closed port. A report
 * from the end of a span is dropped by Reactor and only logged, so the log is checked beside the statuses.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = ["llmgw.tracing.otlp-endpoint=http://127.0.0.1:1/v1/traces"],
)
@Import(FakeChatModelPort.Wiring::class, FakeEmbeddingModelPort.Wiring::class)
@ExtendWith(OutputCaptureExtension::class)
class TracingBlockHoundTest(
    @LocalServerPort port: Int,
    @Autowired private val provider: FakeChatModelPort,
) {
    private val load = Load(port)
    private var mark = 0

    // Skips the class-level capture: docs/knowledge/gotchas/output-capture-all-includes-the-class-level-capture.md
    @BeforeEach
    fun reset(output: CapturedOutput) {
        provider.reset()
        mark = output.length
    }

    // Nothing blocks when nothing is recorded. The WARN comes once in 5 minutes, so in the first test to run.
    @AfterEach
    fun spansWereExported(output: CapturedOutput) {
        if (exported) return
        await().atMost(Duration.ofSeconds(30)).until { "Exporting traces fails" in output.all.substring(mark) }
        exported = true
    }

    private fun assertNothingBlocked(output: CapturedOutput) {
        val log = output.all.substring(mark)
        assertTrue("BlockingOperationError" !in log) { log }
    }

    @Test
    fun `2000 chats pass, from the first request on`(output: CapturedOutput) {
        assertEquals(List(REQUESTS) { 200 }, load.run(REQUESTS) { load.post(CHAT, Load.CHAT_BODY) })
        assertNothingBlocked(output)
    }

    @Test
    fun `2000 embeddings pass, from the first request on`(output: CapturedOutput) {
        assertEquals(List(REQUESTS) { 200 }, load.run(REQUESTS) { load.post(EMBEDDINGS, EMBEDDINGS_BODY) })
        assertNothingBlocked(output)
    }

    @Test
    fun `2000 streams pass, from the first request on`(output: CapturedOutput) {
        val bodies = load.run(REQUESTS) { load.stream().collectList() }

        assertEquals(REQUESTS, bodies.size)
        assertTrue(bodies.all { "[DONE]" in it.joinToString("") }) { bodies.first().toString() }
        assertNothingBlocked(output)
    }

    @Test
    fun `200 cancelled streams pass`(output: CapturedOutput) {
        provider.streamAnswer = {
            flow<ProviderStreamEvent> {
                while (true) {
                    emit(FakeChatModelPort.chunk("Hi"))
                    Mono.delay(Duration.ofMillis(1)).awaitSingle()
                }
            }
        }

        assertEquals(CANCELLED, load.run(CANCELLED) { load.stream().take(1).collectList() }.size)

        await()
            .atMost(Duration.ofSeconds(10))
            .until {
                output.all
                    .substring(mark)
                    .lines()
                    .count { "Stream cancelled" in it } == CANCELLED
            }
        assertNothingBlocked(output)
    }

    private companion object {
        var exported = false
        const val REQUESTS = 2000
        const val CANCELLED = 200
        const val CHAT = "/v1/chat/completions"
        const val EMBEDDINGS = "/v1/embeddings"
        const val EMBEDDINGS_BODY = """{"model":"mock-embedding","input":["Hi",""],"dimensions":3}"""
    }
}

/** At sampling 1.0 every request is one trace: none lost, none doubled. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(RecordingTracingWiring::class, FakeChatModelPort.Wiring::class)
class TraceCompletenessTest(
    @LocalServerPort port: Int,
    @Autowired private val tracing: RecordingTracing,
    @Autowired private val provider: FakeChatModelPort,
) {
    private val load = Load(port)

    @Test
    fun `2000 requests give 2000 server spans, each with its two stages`() {
        provider.reset()
        tracing.reset()

        load.run(REQUESTS) { load.post("/v1/chat/completions", Load.CHAT_BODY) }

        await().atMost(Duration.ofSeconds(10)).until { tracing.spans.size >= SPANS_PER_CHAT * REQUESTS }
        val spans = tracing.spans
        assertEquals(SPANS_PER_CHAT * REQUESTS, spans.size)
        assertEquals(REQUESTS, spans.count { it.kind == SpanKind.SERVER })
        assertEquals(
            setOf(SPANS_PER_CHAT),
            spans
                .groupBy { it.traceId }
                .values
                .map { it.size }
                .toSet(),
        )
    }

    private companion object {
        const val REQUESTS = 2000

        // Server, auth, chat.
        const val SPANS_PER_CHAT = 3
    }
}

private class Load(
    port: Int,
) {
    private val client =
        WebClient
            .builder()
            .baseUrl("http://127.0.0.1:$port")
            .defaultHeader("Authorization", TestKeys.BEARER)
            .build()

    fun <T : Any> run(
        requests: Int,
        request: () -> Mono<T>,
    ): List<T> =
        Flux
            .range(0, requests)
            .flatMap({ request() }, CONCURRENCY)
            .collectList()
            .block(Duration.ofMinutes(2))
            .orEmpty()

    fun post(
        path: String,
        body: String,
    ): Mono<Int> =
        client
            .post()
            .uri(path)
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(body)
            .exchangeToMono { it.toBodilessEntity() }
            .map { it.statusCode.value() }

    fun stream(): Flux<String> =
        client
            .post()
            .uri("/v1/chat/completions")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(CHAT_BODY.dropLast(1) + ""","stream":true}""")
            .exchangeToFlux { it.bodyToFlux(ByteArray::class.java).map(ByteArray::decodeToString) }

    companion object {
        const val CONCURRENCY = 32
        const val CHAT_BODY = """{"model":"mock-chat","messages":[{"role":"user","content":"Hi"}]}"""
    }
}
