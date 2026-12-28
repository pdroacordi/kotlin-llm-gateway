package io.github.pdroacordi.llmgateway.gateway.app.trace

import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

/** The two SDK artifacts bring no metrics export and no bridge that turns every observation into a span. */
class TracingClasspathTest {
    @ParameterizedTest
    @ValueSource(
        strings = [
            "io.micrometer.registry.otlp.OtlpMeterRegistry",
            "io.micrometer.tracing.Tracer",
            "io.micrometer.tracing.otel.bridge.OtelTracer",
            "io.opentelemetry.sdk.autoconfigure.AutoConfiguredOpenTelemetrySdk",
            "org.springframework.boot.opentelemetry.autoconfigure.OpenTelemetrySdkAutoConfiguration",
        ],
    )
    fun `a class that would export or record on its own is absent`(name: String) {
        assertThrows<ClassNotFoundException> { Class.forName(name) }
    }
}
