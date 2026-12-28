package io.github.pdroacordi.llmgateway.gateway.app.trace

import io.github.pdroacordi.llmgateway.gateway.app.ProbeController
import io.github.pdroacordi.llmgateway.gateway.app.config.BlackHoleServer
import io.github.pdroacordi.llmgateway.gateway.app.isolatedGateway
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.context.ConfigurableApplicationContext
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime

/** A collector that is away costs spans and one WARN, never a request (ADR-OBS-01-005). */
@ExtendWith(OutputCaptureExtension::class)
@Timeout(60)
class ExporterFailureTest {
    private fun gateway(
        endpoint: String,
        vararg properties: String,
    ): ConfigurableApplicationContext =
        isolatedGateway()
            .sources(ProbeController::class.java)
            .run("--server.port=0", "--llmgw.tracing.otlp-endpoint=$endpoint", *properties)

    private fun ConfigurableApplicationContext.send(path: String): HttpResponse<String> {
        val port = environment.getRequiredProperty("local.server.port")
        val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path")).build()
        return HTTP.send(request, HttpResponse.BodyHandlers.ofString())
    }

    /** Two bursts, so that a second export fails too and could warn again. */
    private fun assertOneWarning(
        context: ConfigurableApplicationContext,
        output: CapturedOutput,
        mark: Int,
    ) {
        repeat(BURSTS) {
            repeat(REQUESTS) { assertEquals(200, context.send("/test-probe/json").statusCode()) }
            assertEquals(404, context.send("/nope").statusCode())
            await().atMost(WAIT).until { WARNING in output.all.substring(mark) }
            Thread.sleep(BETWEEN_EXPORTS)
        }
        context.close()

        val log = output.all.substring(mark)
        assertFalse(" ERROR " in log) { log }
        assertEquals(1, log.lines().count { " WARN " in it && "otel" in it && WARNING in it }) { log }
        assertFalse(log.lines().any { it.startsWith("\tat ") }) { log }
    }

    @Test
    fun `a refused connection changes no status and gives one WARN and no ERROR`(output: CapturedOutput) {
        val mark = output.length

        assertOneWarning(gateway("http://127.0.0.1:1/v1/traces"), output, mark)
    }

    @Test
    fun `a collector that hangs changes no status and gives one WARN and no ERROR`(output: CapturedOutput) {
        BlackHoleServer().use { collector ->
            val mark = output.length
            val endpoint = "http://127.0.0.1:${collector.port}/v1/traces"

            assertOneWarning(gateway(endpoint, "--llmgw.tracing.export-timeout=300ms"), output, mark)
        }
    }

    @Test
    fun `a collector that hangs does not hold the shutdown past its timeout`() {
        BlackHoleServer().use { collector ->
            val context =
                gateway(
                    "http://127.0.0.1:${collector.port}/v1/traces",
                    "--llmgw.tracing.export-timeout=30s",
                    "--llmgw.tracing.shutdown-timeout=1s",
                )
            context.send("/test-probe/json")

            val closing = measureTime { context.close() }

            assertTrue(closing < CLOSE_LIMIT) { "the close took $closing" }
        }
    }

    @Test
    fun `a shutdown exports the spans still in memory`() {
        OtlpReceiver().use { receiver ->
            val context = gateway(receiver.endpoint)
            val requestId =
                context
                    .send("/test-probe/json")
                    .headers()
                    .firstValue("x-request-id")
                    .orElseThrow()

            context.close()

            assertTrue(requestId in receiver.text())
        }
    }

    private companion object {
        const val WARNING = "Exporting traces fails"
        const val BURSTS = 2
        const val REQUESTS = 50

        // Past the 1 s between two exports, ms.
        const val BETWEEN_EXPORTS = 1500L
        val WAIT: Duration = Duration.ofSeconds(20)

        // 1 s of flush and Reactor Netty's 2 s quiet period, with room. An unbounded flush would take 30 s.
        val CLOSE_LIMIT = 10.seconds
        val HTTP: HttpClient = HttpClient.newHttpClient()
    }
}
