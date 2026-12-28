package io.github.pdroacordi.llmgateway.gateway.app.config

import io.github.pdroacordi.llmgateway.gateway.infra.otel.OtelTracingConfig
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.net.URI
import java.time.Duration
import kotlin.time.Duration.Companion.seconds

class TracingPropertiesTest {
    private val valid = TracingProperties(1.0, Duration.ofSeconds(5), Duration.ofSeconds(3), ENDPOINT)

    private fun refusal(properties: TracingProperties): String =
        assertThrows<IllegalStateException> { properties.toConfig("gateway-app") }.message.orEmpty()

    @Test
    fun `valid values reach the adapter's config`() {
        assertEquals(
            OtelTracingConfig("gateway-app", URI(ENDPOINT), 1.0, 5.seconds, 3.seconds),
            valid.toConfig("gateway-app"),
        )
    }

    @ParameterizedTest
    @ValueSource(strings = ["", " "])
    fun `a blank endpoint turns export off`(endpoint: String) {
        assertNull(valid.copy(otlpEndpoint = endpoint).toConfig("gateway-app").endpoint)
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "127.0.0.1:4318/v1/traces", "/v1/traces", "ftp://host/v1/traces", "http:///v1/traces", "http://host",
            "http://canary@host/v1/traces", "http://host/v1/traces?key=canary", "http://host/v1/traces#canary",
            "http://ho st/v1/traces",
        ],
    )
    fun `an endpoint that is not a bare http URL with a path is refused, and not echoed`(endpoint: String) {
        val message = refusal(valid.copy(otlpEndpoint = endpoint))

        assertTrue("llmgw.tracing.otlp-endpoint" in message) { message }
        assertFalse("canary" in message) { message }
    }

    @ParameterizedTest
    @ValueSource(doubles = [-0.1, 1.1, Double.NaN])
    fun `a ratio outside 0 to 1 is refused`(ratio: Double) {
        assertEquals("llmgw.tracing.sampling-ratio must be 0 to 1.", refusal(valid.copy(samplingRatio = ratio)))
    }

    @ParameterizedTest
    @ValueSource(longs = [0, -1, 31])
    fun `a timeout that is not positive or is above 30s is refused`(seconds: Long) {
        val timeout = Duration.ofSeconds(seconds)

        assertTrue("llmgw.tracing.export-timeout" in refusal(valid.copy(exportTimeout = timeout)))
        assertTrue("llmgw.tracing.shutdown-timeout" in refusal(valid.copy(shutdownTimeout = timeout)))
    }

    private companion object {
        const val ENDPOINT = "http://127.0.0.1:4318/v1/traces"
    }
}
