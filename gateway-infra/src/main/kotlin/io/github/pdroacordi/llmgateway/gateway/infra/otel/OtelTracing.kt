package io.github.pdroacordi.llmgateway.gateway.infra.otel

import io.github.pdroacordi.llmgateway.gateway.core.cache.CacheFinding
import io.github.pdroacordi.llmgateway.gateway.core.cache.CacheOutcome
import io.github.pdroacordi.llmgateway.gateway.core.chat.Deployment
import io.github.pdroacordi.llmgateway.gateway.core.chat.DeploymentId
import io.github.pdroacordi.llmgateway.gateway.core.chat.FinishReason
import io.github.pdroacordi.llmgateway.gateway.core.chat.ModelName
import io.github.pdroacordi.llmgateway.gateway.core.chat.ProviderId
import io.github.pdroacordi.llmgateway.gateway.core.chat.TokenCount
import io.github.pdroacordi.llmgateway.gateway.core.chat.Usage
import io.github.pdroacordi.llmgateway.gateway.core.ratelimit.Admission
import io.github.pdroacordi.llmgateway.gateway.core.ratelimit.LimitKind
import io.github.pdroacordi.llmgateway.gateway.core.trace.AuthScope
import io.github.pdroacordi.llmgateway.gateway.core.trace.Ending
import io.github.pdroacordi.llmgateway.gateway.core.trace.Generation
import io.github.pdroacordi.llmgateway.gateway.core.trace.RequestTracer
import io.github.pdroacordi.llmgateway.gateway.core.trace.ServerResult
import io.github.pdroacordi.llmgateway.gateway.core.trace.ServerTrace
import io.github.pdroacordi.llmgateway.gateway.core.trace.Stage
import io.github.pdroacordi.llmgateway.gateway.core.trace.StageResult
import io.github.pdroacordi.llmgateway.gateway.core.trace.StageSpan
import io.github.pdroacordi.llmgateway.gateway.core.trace.TraceId
import io.opentelemetry.api.common.AttributeKey.stringKey
import io.opentelemetry.api.common.Attributes
import io.opentelemetry.api.metrics.MeterProvider
import io.opentelemetry.api.trace.Span
import io.opentelemetry.api.trace.SpanContext
import io.opentelemetry.api.trace.SpanKind
import io.opentelemetry.api.trace.StatusCode
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator
import io.opentelemetry.context.Context
import io.opentelemetry.context.propagation.TextMapGetter
import io.opentelemetry.exporter.otlp.http.trace.OtlpHttpSpanExporter
import io.opentelemetry.sdk.common.CompletableResultCode
import io.opentelemetry.sdk.resources.Resource
import io.opentelemetry.sdk.trace.SdkTracerProvider
import io.opentelemetry.sdk.trace.SpanLimits
import io.opentelemetry.sdk.trace.SpanProcessor
import io.opentelemetry.sdk.trace.data.SpanData
import io.opentelemetry.sdk.trace.export.BatchSpanProcessor
import io.opentelemetry.sdk.trace.export.SpanExporter
import io.opentelemetry.sdk.trace.samplers.Sampler
import org.slf4j.LoggerFactory
import java.net.URI
import java.util.HexFormat
import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration

/** [endpoint] null turns export off. [samplingRatio] is 0..1, the share of traces recorded. */
data class OtelTracingConfig(
    val serviceName: String,
    val endpoint: URI?,
    val samplingRatio: Double,
    val exportTimeout: Duration,
    val shutdownTimeout: Duration,
)

/**
 * The OpenTelemetry SDK behind core's trace port, and its only user (ADR-OBS-01-001, ADR-OBS-01-002). A span's parent
 * is held by the span itself, never by a thread. Tracing fails open: a defect here costs a span, not a request.
 */
class OtelTracing internal constructor(
    private val provider: SdkTracerProvider,
    private val shutdownTimeout: Duration,
) : RequestTracer,
    AutoCloseable {
    constructor(config: OtelTracingConfig) : this(provider(config), config.shutdownTimeout)

    private val tracer = provider.get(SCOPE)
    private val defects = AtomicLong()

    override fun begin(
        method: String,
        scheme: String?,
        traceparent: String?,
    ): ServerTrace =
        orElse({ Unrecorded(traceIdWithoutTheSdk()) }) {
            val builder =
                tracer
                    .spanBuilder(SpanMapping.serverName(method))
                    .setNoParent()
                    .setSpanKind(SpanKind.SERVER)
            callerOf(traceparent)?.let(builder::addLink)
            OtelServerTrace(builder.startSpan(), method, scheme)
        }

    /**
     * Loads what the first spans would otherwise load on an event loop: the SDK's service providers and the mapping's
     * classes. Its spans go to a processor that drops them.
     */
    fun warmUp() {
        val dropping = BatchSpanProcessor.builder(Dropping).setMeterProvider(MeterProvider.noop()).build()
        OtelTracing(provider(Resource.empty(), Sampler.alwaysOn(), dropping), shutdownTimeout).use(::rehearse)
        OtelTracing(provider(Resource.empty(), Sampler.alwaysOff(), null), shutdownTimeout).use(::rehearse)
    }

    /** Waits for the flush, but no longer than the shutdown timeout: the export worker is a daemon thread. */
    override fun close() {
        provider.shutdown().join(shutdownTimeout.inWholeMilliseconds, TimeUnit.MILLISECONDS)
    }

    // Only the link of ADR-023: not a parent, and with no say in sampling.
    private fun callerOf(traceparent: String?): SpanContext? {
        if (traceparent == null) return null
        val context = W3CTraceContextPropagator.getInstance().extract(Context.root(), traceparent, TraceparentOnly)
        return Span.fromContext(context).spanContext.takeIf { it.isValid }
    }

    private inner class OtelServerTrace(
        private val span: Span,
        private val method: String,
        private val scheme: String?,
    ) : ServerTrace {
        private val context = Context.root().with(span)
        private val ended = AtomicBoolean()

        override val traceId = TraceId(span.spanContext.traceId)

        override fun begin(stage: Stage): StageSpan =
            orElse({ StageSpan { } }) {
                val child =
                    tracer
                        .spanBuilder(SpanMapping.stageName(stage))
                        .setParent(context)
                        .setSpanKind(SpanMapping.kind(stage))
                        .startSpan()
                val childEnded = AtomicBoolean()
                StageSpan { result ->
                    if (childEnded.compareAndSet(false, true)) finish(child) { SpanMapping.stage(stage, result) }
                }
            }

        override fun end(result: ServerResult) {
            if (ended.compareAndSet(false, true)) finish(span) { SpanMapping.server(method, scheme, result) }
        }
    }

    private fun finish(
        span: Span,
        facts: () -> SpanFacts,
    ) = orElse({ }) {
        try {
            if (span.isRecording) {
                val (name, attributes, failed) = facts()
                span.updateName(name)
                span.setAllAttributes(attributes)
                if (failed) span.setStatus(StatusCode.ERROR)
            }
        } finally {
            span.end()
        }
    }

    // The class name only: a message could quote a request.
    @Suppress("TooGenericExceptionCaught")
    private inline fun <T> orElse(
        fallback: () -> T,
        block: () -> T,
    ): T =
        try {
            block()
        } catch (defect: Throwable) {
            if (!defect.isSurvivable) throw defect
            val total = defects.incrementAndGet()
            if (total % DEFECTS_PER_WARNING == 1L) {
                log.warn("A span was lost to a defect in tracing: {}, {} since start", defect.javaClass.name, total)
            }
            fallback()
        }

    // The SDK may be what does not link.
    private fun traceIdWithoutTheSdk(): TraceId {
        val random = ThreadLocalRandom.current()
        return TraceId(HexFormat.of().run { toHexDigits(random.nextLong()) + toHexDigits(random.nextLong()) })
    }

    private class Unrecorded(
        override val traceId: TraceId,
    ) : ServerTrace {
        override fun begin(stage: Stage): StageSpan = StageSpan { }

        override fun end(result: ServerResult) = Unit
    }

    private object TraceparentOnly : TextMapGetter<String> {
        override fun keys(carrier: String): Iterable<String> = listOf(TRACEPARENT)

        override fun get(
            carrier: String?,
            key: String,
        ): String? = carrier.takeIf { key == TRACEPARENT }
    }

    private object Dropping : SpanExporter {
        override fun export(spans: Collection<SpanData>): CompletableResultCode = CompletableResultCode.ofSuccess()

        override fun flush(): CompletableResultCode = CompletableResultCode.ofSuccess()

        override fun shutdown(): CompletableResultCode = CompletableResultCode.ofSuccess()
    }

    internal companion object {
        private const val SCOPE = "io.github.pdroacordi.llmgateway"
        private const val TRACEPARENT = "traceparent"
        private const val DEFECTS_PER_WARNING = 1000L

        // Characters.
        private const val MAX_ATTRIBUTE_LENGTH = 256

        // The SDK's 5 s would lose more spans when the process is killed.
        private val EXPORT_DELAY = 1.seconds
        private const val QUEUE_SIZE = 2048
        private const val BATCH_SIZE = 512

        // Any 5xx: it walks the error branches of the mapping.
        private const val WARM_UP_STATUS = 500
        private val SERVICE_NAME = stringKey("service.name")
        private val log = LoggerFactory.getLogger(OtelTracing::class.java)

        fun provider(
            resource: Resource,
            sampler: Sampler,
            processor: SpanProcessor?,
        ): SdkTracerProvider {
            val limits = SpanLimits.builder().setMaxAttributeValueLength(MAX_ATTRIBUTE_LENGTH).build()
            val builder =
                SdkTracerProvider
                    .builder()
                    .setResource(resource)
                    .setSpanLimits(limits)
                    .setSampler(sampler)
            processor?.let(builder::addSpanProcessor)
            return builder.build()
        }

        private fun provider(config: OtelTracingConfig): SdkTracerProvider {
            val resource =
                Resource.getDefault().merge(Resource.create(Attributes.of(SERVICE_NAME, config.serviceName)))
            // Not recording still gives every request a trace ID, for the log.
            val endpoint = config.endpoint ?: return provider(resource, Sampler.alwaysOff(), null)
            // A root is sampled by our ratio; a stage follows its root.
            val sampler = Sampler.parentBased(Sampler.traceIdRatioBased(config.samplingRatio))
            return provider(resource, sampler, batches(endpoint, config.exportTimeout))
        }

        private fun batches(
            endpoint: URI,
            timeout: Duration,
        ): SpanProcessor {
            val exporter =
                OtlpHttpSpanExporter
                    .builder()
                    .setEndpoint(endpoint.toString())
                    .setTimeout(timeout.toJavaDuration())
                    .setConnectTimeout(timeout.toJavaDuration())
                    .setMeterProvider(MeterProvider.noop())
                    .build()
            return BatchSpanProcessor
                .builder(ReportingSpanExporter(exporter))
                .setMaxQueueSize(QUEUE_SIZE)
                .setMaxExportBatchSize(BATCH_SIZE)
                .setScheduleDelay(EXPORT_DELAY.toJavaDuration())
                .setExporterTimeout(timeout.toJavaDuration())
                .setMeterProvider(MeterProvider.noop())
                .build()
        }

        private fun rehearse(tracing: OtelTracing) {
            val deployment = Deployment(DeploymentId("warm-up"), ProviderId("warm-up"), ModelName("warm-up"))
            val usage = Usage(TokenCount(1), TokenCount(1), TokenCount(1), estimated = true)
            val generation = Generation("warm-up", deployment.model, listOf(FinishReason("stop")), usage, 1.seconds)
            val stages =
                AuthScope.entries.map(Stage::Authentication) +
                    Stage.RateLimit +
                    Stage.CacheLookup +
                    Stage.Chat(deployment, stream = true) +
                    Stage.Embeddings(deployment)
            val endings =
                listOf(Ending.Passed, Ending.Failed(WARM_UP_STATUS, "warm_up"), Ending.Cancelled, Ending.Crashed)
            val trace = tracing.begin("GET", "http", "00-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-01")
            val refused = Admission.Refused(LimitKind.TOKENS, 1.seconds, null, null)
            val hit = CacheFinding(CacheOutcome.HIT, 1.seconds)
            stages.forEach { stage ->
                endings.forEach { trace.begin(stage).end(StageResult(it, generation, refused, hit)) }
            }
            trace.end(ServerResult(WARM_UP_STATUS, "/warm-up", null, null, "warm_up", disconnected = true))
        }
    }
}
