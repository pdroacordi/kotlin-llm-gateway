package io.github.pdroacordi.llmgateway.gateway.app.trace

import io.github.pdroacordi.llmgateway.gateway.app.ProbeController
import io.github.pdroacordi.llmgateway.gateway.app.chat.FakeChatModelPort
import io.github.pdroacordi.llmgateway.gateway.core.team.TestKeys
import io.github.pdroacordi.llmgateway.gateway.infra.otel.RecordingTracing
import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.api.common.AttributeKey.booleanKey
import io.opentelemetry.api.common.AttributeKey.longKey
import io.opentelemetry.api.common.AttributeKey.stringArrayKey
import io.opentelemetry.api.common.AttributeKey.stringKey
import io.opentelemetry.api.trace.SpanKind
import io.opentelemetry.api.trace.StatusCode
import io.opentelemetry.sdk.trace.data.SpanData
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flow
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.annotation.Import
import java.io.IOException
import java.net.Socket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.CountDownLatch

/** On Boot's own server over real sockets: the decorator must sit outside the mapper (ADR-OBS-01-003). */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(RecordingTracingWiring::class, ProbeController::class, FakeChatModelPort.Wiring::class)
class ServerSpanDecoratorTest(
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

    private fun send(
        path: String,
        method: String = "GET",
        vararg headers: String,
    ): HttpResponse<String> {
        val request =
            HttpRequest
                .newBuilder(URI.create("http://127.0.0.1:$port$path"))
                .method(method, HttpRequest.BodyPublishers.noBody())
                .header("Authorization", TestKeys.BEARER)
        if (headers.isNotEmpty()) request.headers(*headers)
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString())
    }

    // The client can have its answer before the server's last signal.
    private fun serverSpan(): SpanData {
        await().atMost(WAIT).until { tracing.spans.any { it.kind == SpanKind.SERVER } }
        return tracing.spans.single { it.kind == SpanKind.SERVER }
    }

    private fun SpanData.status(): Long? = attributes.get(STATUS)

    @Test
    fun `a 404 has its final status, written by the mapper, and no path in its name`() {
        val response = send("/nope/canary")

        val span = serverSpan()
        assertEquals("GET", span.name)
        assertEquals(404L, span.status())
        assertEquals("unknown_url", span.attributes.get(CODE))
        assertEquals(StatusCode.UNSET, span.status.statusCode)
        assertEquals(response.requestId(), span.attributes.get(REQUEST_ID)?.single())
        assertTrue("canary" !in span.toString()) { span.toString() }
    }

    @Test
    fun `the filter sees the span - the request ID it generates is on it`() {
        val response = send("/test-probe/json")

        val span = serverSpan()
        assertEquals(listOf(response.requestId()), span.attributes.get(REQUEST_ID))
        assertEquals("GET /test-probe/json", span.name)
        assertEquals(200L, span.status())
        assertNull(span.attributes.get(DISCONNECTED))
    }

    @ParameterizedTest
    @CsvSource(
        "/v1/chat/completions, sk-wrong, 401, invalid_api_key, UNSET",
        "/v1/chat/completions, , 405, method_not_allowed, UNSET",
        "/test-probe/boom, , 500, internal_error, ERROR",
    )
    fun `an error reply gives the status and code the client got`(
        path: String,
        key: String?,
        status: Long,
        code: String,
        spanStatus: StatusCode,
    ) {
        val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path"))
        request.header("Authorization", key?.let { "Bearer $it" } ?: TestKeys.BEARER)
        val response = http.send(request.build(), HttpResponse.BodyHandlers.ofString())

        val span = serverSpan()
        assertEquals(status, response.statusCode().toLong())
        assertEquals(status, span.status())
        assertEquals(code, span.attributes.get(CODE))
        assertEquals(spanStatus, span.status.statusCode)
        assertEquals(if (status >= 500) code else null, span.attributes.get(ERROR_TYPE))
    }

    @Test
    fun `a failure after commit is an error on a 200`() {
        runCatching { send("/test-probe/committed-chunk") }.exceptionOrNull().let { assertTrue(it is IOException) }

        val span = serverSpan()
        assertEquals(200L, span.status())
        assertEquals("internal_error", span.attributes.get(ERROR_TYPE))
        assertEquals(StatusCode.ERROR, span.status.statusCode)
        assertTrue(span.events.isEmpty())
    }

    @Test
    fun `a client that leaves before the first byte gives one span with no status`() {
        val entered = CountDownLatch(1)
        provider.streamAnswer = {
            flow {
                entered.countDown()
                awaitCancellation()
            }
        }

        openStream().use { entered.await() }

        val span = serverSpan()
        assertNull(span.status())
        assertEquals(true, span.attributes.get(DISCONNECTED))
        assertEquals(StatusCode.UNSET, span.status.statusCode)
        assertStaysOne()
    }

    @Test
    fun `a client that leaves during the body gives one span with the committed status`() {
        provider.streamAnswer = {
            flow {
                emit(FakeChatModelPort.chunk("Hi"))
                awaitCancellation()
            }
        }

        openStream().use { it.getInputStream().read() }

        val span = serverSpan()
        assertEquals(200L, span.status())
        assertEquals(StatusCode.UNSET, span.status.statusCode)
        // Not llmgw.client.disconnected: a close can complete the write normally, so only the chat span is sure
        // (docs/knowledge/gotchas/reactor-netty-close-completes-the-write-mono-normally.md).
        await().atMost(WAIT).until { tracing.spans.any { it.attributes.get(CANCELLED) == true } }
        assertStaysOne()
    }

    @Test
    fun `actuator requests have no span`() {
        assertEquals(200, send("/actuator/health").statusCode())
        send("/test-probe/json")

        assertEquals("GET /test-probe/json", serverSpan().name)
        assertEquals(1, tracing.spans.size)
    }

    @ParameterizedTest
    @ValueSource(strings = ["00", "01"])
    fun `a caller's traceparent is a link on a trace of our own`(flags: String) {
        send("/test-probe/json", "GET", "traceparent", "00-$CALLER-b7ad6b7169203331-$flags", "b3", "$CALLER-1-1")

        val span = serverSpan()
        assertNotEquals(CALLER, span.traceId)
        assertEquals(
            CALLER,
            span.links
                .single()
                .spanContext.traceId,
        )
    }

    @Test
    fun `a repeated traceparent is ignored`() {
        val value = "00-$CALLER-b7ad6b7169203331-01"
        val response = send("/test-probe/json", "GET", "traceparent", value, "traceparent", value)

        assertEquals(200, response.statusCode())
        assertTrue(serverSpan().links.isEmpty())
    }

    private fun HttpResponse<String>.requestId(): String = headers().firstValue("x-request-id").orElseThrow()

    private fun openStream(): Socket {
        val socket = Socket("127.0.0.1", port)
        socket.soTimeout = 5000
        val request =
            "POST /v1/chat/completions HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Type: application/json\r\n" +
                "Authorization: ${TestKeys.BEARER}\r\nContent-Length: ${STREAM.length}\r\n\r\n$STREAM"
        socket.getOutputStream().write(request.encodeToByteArray())
        return socket
    }

    private fun assertStaysOne() {
        await()
            .during(Duration.ofMillis(200))
            .atMost(WAIT)
            .until { tracing.spans.count { it.kind == SpanKind.SERVER } == 1 }
    }

    private companion object {
        const val STREAM = """{"model":"mock-chat","messages":[{"role":"user","content":"Hi"}],"stream":true}"""
        const val CALLER = "0af7651916cd43dd8448eb211c80319c"
        val WAIT: Duration = Duration.ofSeconds(5)
        val STATUS: AttributeKey<Long> = longKey("http.response.status_code")
        val CODE: AttributeKey<String> = stringKey("llmgw.error.code")
        val ERROR_TYPE: AttributeKey<String> = stringKey("error.type")
        val REQUEST_ID: AttributeKey<List<String>> = stringArrayKey("http.response.header.x-request-id")
        val DISCONNECTED: AttributeKey<Boolean> = booleanKey("llmgw.client.disconnected")
        val CANCELLED: AttributeKey<Boolean> = booleanKey("llmgw.cancelled")
    }
}
