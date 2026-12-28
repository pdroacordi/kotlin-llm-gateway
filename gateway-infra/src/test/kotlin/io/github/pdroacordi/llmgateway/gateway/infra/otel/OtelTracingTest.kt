package io.github.pdroacordi.llmgateway.gateway.infra.otel

import com.sun.net.httpserver.HttpServer
import io.github.pdroacordi.llmgateway.gateway.core.chat.Deployment
import io.github.pdroacordi.llmgateway.gateway.core.chat.DeploymentId
import io.github.pdroacordi.llmgateway.gateway.core.chat.ModelName
import io.github.pdroacordi.llmgateway.gateway.core.chat.ProviderId
import io.github.pdroacordi.llmgateway.gateway.core.trace.AuthScope
import io.github.pdroacordi.llmgateway.gateway.core.trace.Ending
import io.github.pdroacordi.llmgateway.gateway.core.trace.ServerResult
import io.github.pdroacordi.llmgateway.gateway.core.trace.Stage
import io.github.pdroacordi.llmgateway.gateway.core.trace.StageResult
import io.opentelemetry.api.common.Attributes
import io.opentelemetry.api.trace.SpanId
import io.opentelemetry.api.trace.SpanKind
import io.opentelemetry.api.trace.StatusCode
import io.opentelemetry.context.Context
import io.opentelemetry.sdk.resources.Resource
import io.opentelemetry.sdk.trace.data.LinkData
import io.opentelemetry.sdk.trace.data.SpanData
import io.opentelemetry.sdk.trace.samplers.Sampler
import io.opentelemetry.sdk.trace.samplers.SamplingResult
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime

class OtelTracingTest {
    private val recording = RecordingTracing()

    private fun span(name: String): SpanData = recording.spans.single { it.name == name }

    private fun config(
        endpoint: String?,
        ratio: Double = 1.0,
        shutdown: Duration = 2.seconds,
    ) = OtelTracingConfig("gateway-test", endpoint?.let(::URI), ratio, 5.seconds, shutdown)

    @Test
    fun `stages are children of the server span, whichever ends first`() {
        val trace = recording.begin("POST", "http", null)
        trace.begin(AUTH).end(StageResult(Ending.Passed))
        val chat = trace.begin(CHAT)
        trace.end(OK)
        chat.end(StageResult(Ending.Failed(504, "upstream_timeout")))

        assertEquals(listOf("auth", "POST /route", "chat m"), recording.spans.map { it.name })
        assertEquals(setOf(trace.traceId.value), recording.spans.map { it.traceId }.toSet())
        assertEquals(SpanId.getInvalid(), span("POST /route").parentSpanId)
        assertEquals(span("POST /route").spanId, span("auth").parentSpanId)
        assertEquals(span("POST /route").spanId, span("chat m").parentSpanId)
        assertEquals(StatusCode.ERROR, span("chat m").status.statusCode)
        assertEquals("", span("chat m").status.description)
        assertEquals(StatusCode.UNSET, span("auth").status.statusCode)
        assertTrue(recording.spans.all { it.events.isEmpty() })
    }

    @ParameterizedTest
    @ValueSource(strings = ["01", "00"])
    fun `a caller's traceparent is a link, and neither a parent nor a sampling decision`(flags: String) {
        val trace = recording.begin("GET", "http", "00-$CALLER_TRACE-$CALLER_SPAN-$flags")
        trace.end(OK)

        val server = recording.spans.single()
        assertNotEquals(CALLER_TRACE, trace.traceId.value)
        assertEquals(SpanId.getInvalid(), server.parentSpanId)
        val link = server.links.single().spanContext
        assertEquals(CALLER_TRACE, link.traceId)
        assertEquals(CALLER_SPAN, link.spanId)
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "", "garbage", "00-00000000000000000000000000000000-b7ad6b7169203331-01",
            "00-0af7651916cd43dd8448eb211c80319c-0000000000000000-01",
            "ff-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-01",
        ],
    )
    fun `a malformed traceparent is ignored`(traceparent: String) {
        recording.begin("GET", "http", traceparent).end(OK)

        assertTrue(
            recording.spans
                .single()
                .links
                .isEmpty(),
        )
    }

    @Test
    fun `a caller's sampled flag does not override a ratio of 0`() {
        val posts =
            receiving { endpoint ->
                OtelTracing(config(endpoint, ratio = 0.0)).use {
                    it.begin("GET", "http", "00-$CALLER_TRACE-$CALLER_SPAN-01").end(OK)
                }
            }

        assertEquals(0, posts.size)
    }

    @Test
    fun `the second end of a server span and of a stage is ignored`() {
        val trace = recording.begin("GET", "http", null)
        val auth = trace.begin(AUTH)
        auth.end(StageResult(Ending.Passed))
        auth.end(StageResult(Ending.Crashed))
        trace.end(OK)
        trace.end(OK.copy(status = 500))

        assertEquals(2, recording.spans.size)
        assertTrue(recording.spans.all { it.status.statusCode == StatusCode.UNSET })
    }

    @Test
    fun `with no endpoint every request still has a trace ID of its own`() {
        OtelTracing(config(null)).use { tracing ->
            tracing.warmUp()
            val ids =
                List(100) {
                    tracing
                        .begin("GET", "http", null)
                        .also { trace -> trace.end(OK) }
                        .traceId.value
                }

            assertEquals(100, ids.toSet().size)
            assertTrue(ids.all { id -> Regex("[0-9a-f]{32}").matches(id) && id.any { it != '0' } }) { ids[0] }
        }
    }

    @Test
    fun `close flushes what ended, under the service's name`() {
        val posts =
            receiving { endpoint ->
                OtelTracing(config(endpoint)).use { tracing ->
                    tracing.warmUp()
                    tracing.begin("GET", "http", null).end(OK)
                }
            }

        // ISO-8859-1 maps each byte to one character, so text in the protobuf stays searchable.
        val bytes = posts.joinToString("") { it.toString(Charsets.ISO_8859_1) }
        assertTrue("gateway-test" in bytes && "GET /route" in bytes) { bytes }
        assertTrue("warm-up" !in bytes && "warm_up" !in bytes) { bytes }
    }

    @Test
    fun `close is bounded by the shutdown timeout when the collector accepts and hangs`() {
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { hung ->
            val tracing =
                OtelTracing(config("http://127.0.0.1:${hung.localPort}/v1/traces", shutdown = 300.milliseconds))
            tracing.begin("GET", "http", null).end(OK)

            val elapsed = measureTime(tracing::close)

            assertTrue(elapsed in 250.milliseconds..2.seconds) { "$elapsed" }
        }
    }

    // The cost of tracing failing here would be the request ID and the error envelope: begin runs outside the mapper.
    @Test
    fun `an SDK that does not link costs the spans, and the request keeps a trace ID`() {
        val traceIds =
            List(2) {
                failing(NoClassDefFoundError("canary")).use { tracing ->
                    val trace = tracing.begin("GET", "http", null)
                    trace.begin(AUTH).end(StageResult(Ending.Passed))
                    trace.end(OK)
                    trace.traceId.value
                }
            }

        assertTrue(traceIds.all(Regex("[0-9a-f]{32}")::matches)) { traceIds.toString() }
        assertEquals(2, traceIds.toSet().size)
    }

    @Test
    fun `a fatal error and one of an unknown kind, as BlockHound's is, propagate`() {
        listOf(OutOfMemoryError(), object : Error() {}).forEach { fatal ->
            failing(fatal).use { tracing ->
                assertSame(fatal, assertThrows<Error> { tracing.begin("GET", "http", null) })
            }
        }
    }

    private fun failing(failure: Throwable): OtelTracing {
        val sampler =
            object : Sampler {
                override fun shouldSample(
                    parentContext: Context,
                    traceId: String,
                    name: String,
                    spanKind: SpanKind,
                    attributes: Attributes,
                    parentLinks: List<LinkData>,
                ): SamplingResult = throw failure

                override fun getDescription(): String = "failing"
            }
        return OtelTracing(OtelTracing.provider(Resource.empty(), sampler, null), 1.seconds)
    }

    private fun receiving(block: (String) -> Unit): List<ByteArray> {
        val posts = CopyOnWriteArrayList<ByteArray>()
        val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        server.createContext("/v1/traces") { exchange ->
            posts += exchange.requestBody.readAllBytes()
            exchange.sendResponseHeaders(200, -1)
            exchange.close()
        }
        server.start()
        try {
            block("http://127.0.0.1:${server.address.port}/v1/traces")
        } finally {
            server.stop(0)
        }
        return posts
    }

    private companion object {
        const val CALLER_TRACE = "0af7651916cd43dd8448eb211c80319c"
        const val CALLER_SPAN = "b7ad6b7169203331"
        val AUTH = Stage.Authentication(AuthScope.TEAM)
        val CHAT = Stage.Chat(Deployment(DeploymentId("d"), ProviderId("p"), ModelName("m")), stream = false)
        val OK = ServerResult(200, "/route", null, null, null, disconnected = false)
    }
}
