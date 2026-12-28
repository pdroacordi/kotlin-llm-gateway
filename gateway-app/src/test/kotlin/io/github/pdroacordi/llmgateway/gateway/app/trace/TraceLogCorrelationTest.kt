package io.github.pdroacordi.llmgateway.gateway.app.trace

import io.github.pdroacordi.llmgateway.gateway.app.ProbeController
import io.github.pdroacordi.llmgateway.gateway.app.chat.FakeChatModelPort
import io.github.pdroacordi.llmgateway.gateway.core.chat.ProviderStreamEvent
import io.github.pdroacordi.llmgateway.gateway.core.error.ProviderFailure
import io.github.pdroacordi.llmgateway.gateway.core.team.TestKeys
import io.github.pdroacordi.llmgateway.gateway.infra.otel.RecordingTracing
import io.opentelemetry.api.common.AttributeKey.stringArrayKey
import kotlinx.coroutines.flow.flowOf
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.annotation.Import
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/** The third bracket of the correlation prefix is the trace of the request in the first. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(RecordingTracingWiring::class, ProbeController::class, FakeChatModelPort.Wiring::class)
@ExtendWith(OutputCaptureExtension::class)
class TraceLogCorrelationTest(
    @LocalServerPort private val port: Int,
    @Autowired private val tracing: RecordingTracing,
    @Autowired private val provider: FakeChatModelPort,
) {
    private val http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()

    @BeforeEach
    fun reset() {
        provider.reset()
        tracing.reset()
    }

    /** Returns the request ID. */
    private fun send(
        path: String,
        body: String? = null,
    ): String {
        val request =
            HttpRequest
                .newBuilder(URI.create("http://127.0.0.1:$port$path"))
                .header("Authorization", TestKeys.BEARER)
                .header("Content-Type", "application/json")
        body?.let { request.POST(HttpRequest.BodyPublishers.ofString(it)) }
        val response = http.send(request.build(), HttpResponse.BodyHandlers.ofString())
        return response.headers().firstValue("x-request-id").orElseThrow()
    }

    private fun traceOf(requestId: String): String {
        val key = stringArrayKey("http.response.header.x-request-id")
        await().atMost(WAIT).until { tracing.spans.any { it.attributes.get(key) == listOf(requestId) } }
        return tracing.spans.first { it.attributes.get(key) == listOf(requestId) }.traceId
    }

    private fun assertPrefixed(
        requestId: String,
        marker: String,
        output: CapturedOutput,
    ) {
        await().atMost(WAIT).until { output.all.lines().any { marker in it && requestId in it } }
        val lines = output.all.lines().filter { "[$requestId]" in it }
        val prefix = Regex("\\[$requestId] \\[[^]]*] \\[${traceOf(requestId)}] ")
        assertTrue(lines.all { prefix.containsMatchIn(it) }) { lines.joinToString("\n") }
    }

    @Test
    fun `a line of a handler after a dispatcher hop has the trace ID`(output: CapturedOutput) {
        assertPrefixed(send("/test-probe/context"), ProbeController.CONTEXT_LOG_LINE, output)
    }

    @ParameterizedTest
    @CsvSource("/test-probe/boom, Request failed with status 500", "/test-probe/committed, after the response was")
    fun `a line of the mapper has the trace ID, before and after commit`(
        path: String,
        marker: String,
        output: CapturedOutput,
    ) {
        assertPrefixed(send(path), marker, output)
    }

    @Test
    fun `the line of a failed stream has the team and the trace ID`(output: CapturedOutput) {
        provider.streamAnswer = {
            flowOf(FakeChatModelPort.chunk("Hi"), ProviderStreamEvent.Failed(ProviderFailure.UpstreamError))
        }
        val requestId =
            send(
                "/v1/chat/completions",
                """{"model":"m","messages":[{"role":"user","content":"Hi"}],"stream":true}""",
            )

        assertPrefixed(requestId, "Stream failed", output)
        val line = output.all.lines().first { "Stream failed" in it && requestId in it }
        assertTrue("[$requestId] [${TestKeys.TEAM_ID}] [${traceOf(requestId)}] " in line) { line }
    }

    private companion object {
        val WAIT: Duration = Duration.ofSeconds(5)
    }
}

/** No endpoint, as in every other test: nothing is recorded, and the log still has a trace ID per request. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(ProbeController::class)
@ExtendWith(OutputCaptureExtension::class)
class UntracedLogCorrelationTest(
    @LocalServerPort private val port: Int,
) {
    @Test
    fun `with export off two requests log two trace IDs`(output: CapturedOutput) {
        val http = HttpClient.newHttpClient()
        val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/test-probe/context")).build()
        val requestIds =
            List(2) {
                http
                    .send(request, HttpResponse.BodyHandlers.ofString())
                    .headers()
                    .firstValue("x-request-id")
                    .orElseThrow()
            }

        val traceIds =
            requestIds.map { id ->
                val line = output.all.lines().single { ProbeController.CONTEXT_LOG_LINE in it && "[$id]" in it }
                checkNotNull(Regex("\\[$id] \\[] \\[([0-9a-f]{32})] ").find(line)) { line }.groupValues[1]
            }
        assertEquals(2, traceIds.toSet().size)
    }
}
