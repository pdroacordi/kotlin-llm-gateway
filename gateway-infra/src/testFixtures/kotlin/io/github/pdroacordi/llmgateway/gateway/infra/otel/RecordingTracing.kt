package io.github.pdroacordi.llmgateway.gateway.infra.otel

import io.github.pdroacordi.llmgateway.gateway.core.trace.RequestTracer
import io.opentelemetry.sdk.resources.Resource
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter
import io.opentelemetry.sdk.trace.data.SpanData
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor
import io.opentelemetry.sdk.trace.samplers.Sampler
import kotlin.time.Duration.Companion.seconds

/** The real adapter at ratio 1.0 over memory; a span is here as soon as it ends. */
class RecordingTracing private constructor(
    private val exporter: InMemorySpanExporter,
    private val tracing: OtelTracing,
) : RequestTracer by tracing,
    AutoCloseable by tracing {
    constructor() : this(InMemorySpanExporter.create())

    private constructor(exporter: InMemorySpanExporter) : this(
        exporter,
        OtelTracing(
            OtelTracing.provider(Resource.empty(), Sampler.alwaysOn(), SimpleSpanProcessor.create(exporter)),
            1.seconds,
        ).also(OtelTracing::warmUp),
    )

    /** Ended spans, in the order they ended. */
    val spans: List<SpanData> get() = exporter.finishedSpanItems

    fun reset() = exporter.reset()
}
