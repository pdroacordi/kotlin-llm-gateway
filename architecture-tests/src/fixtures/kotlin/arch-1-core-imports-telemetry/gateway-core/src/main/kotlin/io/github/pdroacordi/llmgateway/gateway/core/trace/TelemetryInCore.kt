package io.github.pdroacordi.llmgateway.gateway.core.trace

import io.micrometer.observation.ObservationRegistry
import io.opentelemetry.api.trace.Span

class TelemetryInCore(
    val span: Span,
    val registry: ObservationRegistry,
    val inline: io.opentelemetry.context.Context,
)
