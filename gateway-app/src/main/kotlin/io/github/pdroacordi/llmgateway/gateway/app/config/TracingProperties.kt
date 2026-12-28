package io.github.pdroacordi.llmgateway.gateway.app.config

import io.github.pdroacordi.llmgateway.gateway.infra.otel.OtelTracingConfig
import org.springframework.boot.context.properties.ConfigurationProperties
import java.net.URI
import java.net.URISyntaxException
import java.time.Duration
import kotlin.time.toKotlinDuration

/** `llmgw.tracing.*`. A blank [otlpEndpoint] turns export off. [samplingRatio] is 0..1, the share recorded. */
@ConfigurationProperties("llmgw.tracing")
data class TracingProperties(
    val samplingRatio: Double,
    val exportTimeout: Duration,
    val shutdownTimeout: Duration,
    val otlpEndpoint: String = "",
) {
    fun toConfig(serviceName: String): OtelTracingConfig {
        check(samplingRatio in 0.0..1.0) { "$PREFIX.sampling-ratio must be 0 to 1." }
        bounded("export-timeout", exportTimeout)
        bounded("shutdown-timeout", shutdownTimeout)
        return OtelTracingConfig(
            serviceName = serviceName,
            endpoint = endpoint(),
            samplingRatio = samplingRatio,
            exportTimeout = exportTimeout.toKotlinDuration(),
            shutdownTimeout = shutdownTimeout.toKotlinDuration(),
        )
    }

    private fun bounded(
        name: String,
        value: Duration,
    ) {
        check(value.isPositive && value <= MAX_TIMEOUT) { "$PREFIX.$name must be positive and at most 30s." }
    }

    // The value is not echoed: user info and a query are what this refuses.
    private fun endpoint(): URI? {
        if (otlpEndpoint.isBlank()) return null
        val url =
            try {
                URI(otlpEndpoint)
            } catch (_: URISyntaxException) {
                null
            }
        check(url != null && url.isBareHttp()) {
            "$PREFIX.otlp-endpoint must be blank, or an http or https URL with a host and a path, and no user info, " +
                "query or fragment."
        }
        return url
    }

    private fun URI.isBareHttp(): Boolean {
        val located = scheme in SCHEMES && host != null && !path.isNullOrEmpty()
        return located && listOf(rawUserInfo, rawQuery, rawFragment).all { it == null }
    }

    private companion object {
        const val PREFIX = "llmgw.tracing"
        val SCHEMES = setOf("http", "https")
        val MAX_TIMEOUT: Duration = Duration.ofSeconds(30)
    }
}
