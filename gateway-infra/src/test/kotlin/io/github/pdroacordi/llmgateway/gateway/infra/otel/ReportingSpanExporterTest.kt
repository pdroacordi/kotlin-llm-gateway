package io.github.pdroacordi.llmgateway.gateway.infra.otel

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.sun.net.httpserver.HttpServer
import io.opentelemetry.api.trace.SpanKind
import io.opentelemetry.exporter.internal.FailedExportException
import io.opentelemetry.exporter.otlp.http.trace.OtlpHttpSpanExporter
import io.opentelemetry.sdk.common.CompletableResultCode
import io.opentelemetry.sdk.common.export.HttpResponse
import io.opentelemetry.sdk.testing.trace.TestSpanData
import io.opentelemetry.sdk.trace.data.SpanData
import io.opentelemetry.sdk.trace.data.StatusData
import io.opentelemetry.sdk.trace.export.SpanExporter
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.slf4j.LoggerFactory
import java.io.IOException
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

class ReportingSpanExporterTest {
    private class Scripted : SpanExporter {
        var answer: () -> CompletableResultCode = CompletableResultCode::ofSuccess

        override fun export(spans: Collection<SpanData>): CompletableResultCode = answer()

        override fun flush(): CompletableResultCode = CompletableResultCode.ofSuccess()

        override fun shutdown(): CompletableResultCode = CompletableResultCode.ofSuccess()
    }

    private class Status(
        private val code: Int,
    ) : HttpResponse {
        override fun getStatusCode(): Int = code

        override fun getStatusMessage(): String = CANARY

        override fun getResponseBody(): ByteArray = CANARY.encodeToByteArray()
    }

    private val delegate = Scripted()
    private val time = TestTimeSource()
    private val exporter = ReportingSpanExporter(delegate, time)
    private val logger = LoggerFactory.getLogger(ReportingSpanExporter::class.java) as Logger
    private val appender = ListAppender<ILoggingEvent>()

    @BeforeEach
    fun listen() {
        appender.start()
        logger.addAppender(appender)
    }

    @AfterEach
    fun stopListening() {
        logger.detachAppender(appender)
    }

    private fun failWith(failure: Throwable) {
        delegate.answer = { CompletableResultCode.ofExceptionalFailure(failure) }
    }

    private fun lines(): List<Pair<Level, String>> = appender.list.map { it.level to it.formattedMessage }

    @Test
    fun `success alone logs nothing`() {
        assertTrue(exporter.export(listOf(SPAN)).isSuccess)

        assertEquals(emptyList<Pair<Level, String>>(), lines())
    }

    @Test
    fun `an outage is one WARN with the class of the cause, one more after 5 minutes and one INFO on recovery`() {
        failWith(FailedExportException.httpFailedExceptionally(ConnectException(CANARY)))
        assertFalse(exporter.export(listOf(SPAN, SPAN)).isSuccess)
        time += 4.minutes
        exporter.export(listOf(SPAN))
        time += 1.minutes
        exporter.export(listOf(SPAN))
        delegate.answer = CompletableResultCode::ofSuccess
        exporter.export(listOf(SPAN))
        exporter.export(listOf(SPAN))

        assertEquals(
            listOf(
                Level.WARN to
                    "Exporting traces fails (java.net.ConnectException): 2 spans $LOSS",
                Level.WARN to
                    "Exporting traces fails (java.net.ConnectException): 4 spans $LOSS",
                Level.INFO to "Exporting traces works again: 4 spans $LOSS",
            ),
            lines(),
        )
    }

    @Test
    fun `an error answer names the status and not the body`() {
        failWith(FailedExportException.httpFailedWithResponse(Status(503)))
        exporter.export(listOf(SPAN))

        assertEquals(
            Level.WARN to "Exporting traces fails (HTTP status 503): 1 spans $LOSS",
            lines().single(),
        )
    }

    // On the wire, not with an exception built here: an upgrade can change what the exporter puts in its result.
    @Test
    fun `the real exporter's results still give the status and the cause`() {
        val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        server.createContext("/") { exchange ->
            exchange.sendResponseHeaders(400, -1)
            exchange.close()
        }
        server.start()
        listOf("http://127.0.0.1:${server.address.port}/v1/traces", "http://127.0.0.1:1/v1/traces").forEach { url ->
            val real =
                OtlpHttpSpanExporter
                    .builder()
                    .setEndpoint(url)
                    .setRetryPolicy(null)
                    .build()
            ReportingSpanExporter(real).export(listOf(SPAN)).join(10, TimeUnit.SECONDS)
            real.close()
        }
        server.stop(0)

        assertEquals(2, lines().size)
        assertTrue("(HTTP status 400)" in lines()[0].second) { lines().toString() }
        assertTrue("(java.net.ConnectException)" in lines()[1].second) { lines().toString() }
    }

    @Test
    fun `an exporter that throws or gives no reason is an outage too, not an exception`() {
        delegate.answer = { throw IllegalStateException(CANARY, IOException()) }
        assertFalse(exporter.export(listOf(SPAN)).isSuccess)

        delegate.answer = CompletableResultCode::ofFailure
        time += 6.minutes
        assertFalse(exporter.export(listOf(SPAN)).isSuccess)

        assertEquals(2, lines().size)
        assertTrue("no reason given" in lines().last().second) { lines().toString() }
        assertFalse(CANARY in lines().toString())
    }

    @Test
    fun `a collector that fails and recovers in turn is one WARN and one INFO in 5 minutes, and loses no count`() {
        repeat(FLAPS) {
            delegate.answer = CompletableResultCode::ofFailure
            exporter.export(listOf(SPAN))
            delegate.answer = CompletableResultCode::ofSuccess
            exporter.export(listOf(SPAN))
            time += 1.seconds
        }
        assertEquals(listOf(Level.WARN, Level.INFO), lines().map { it.first })

        time += 5.minutes
        delegate.answer = CompletableResultCode::ofFailure
        exporter.export(listOf(SPAN))

        assertEquals(3, lines().size)
        assertTrue(": ${FLAPS + 1} spans lost since start" in lines().last().second) { lines().toString() }
    }

    @Test
    fun `a dependency that does not link is an outage, named by its class`() {
        delegate.answer = { throw NoClassDefFoundError(CANARY) }

        assertFalse(exporter.export(listOf(SPAN)).isSuccess)

        assertTrue("(java.lang.NoClassDefFoundError)" in lines().single().second) { lines().toString() }
    }

    @Test
    fun `a fatal error and one of an unknown kind, as BlockHound's is, propagate`() {
        listOf(OutOfMemoryError(), object : Error() {}).forEach { fatal ->
            delegate.answer = { throw fatal }
            assertSame(fatal, assertThrows<Error> { exporter.export(listOf(SPAN)) })
        }
    }

    private companion object {
        const val LOSS = "lost since start, queue drops not counted"
        const val FLAPS = 10
        const val CANARY = "canary-text"
        val SPAN: SpanData =
            TestSpanData
                .builder()
                .setName("span")
                .setKind(SpanKind.INTERNAL)
                .setStatus(StatusData.unset())
                .setStartEpochNanos(1)
                .setEndEpochNanos(2)
                .setHasEnded(true)
                .build()
    }
}
