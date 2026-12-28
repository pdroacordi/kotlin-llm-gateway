package io.github.pdroacordi.llmgateway.gateway.infra.otel

import io.github.pdroacordi.llmgateway.gateway.core.trace.AuthScope
import io.github.pdroacordi.llmgateway.gateway.core.trace.Ending
import io.github.pdroacordi.llmgateway.gateway.core.trace.ServerResult
import io.github.pdroacordi.llmgateway.gateway.core.trace.Stage
import io.github.pdroacordi.llmgateway.gateway.core.trace.StageResult
import io.opentelemetry.sdk.common.CompletableResultCode
import io.opentelemetry.sdk.resources.Resource
import io.opentelemetry.sdk.trace.data.SpanData
import io.opentelemetry.sdk.trace.export.BatchSpanProcessor
import io.opentelemetry.sdk.trace.export.SpanExporter
import io.opentelemetry.sdk.trace.samplers.Sampler
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import reactor.core.scheduler.Schedulers
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds

/**
 * Requests rarely end two spans in the same instant. This makes threads meet at the processor's queue, which an
 * exporter that keeps up holds below its limit. Without [SpanQueueBlockHoundIntegration] BlockHound reports the parks.
 */
class SpanQueueBlockHoundTest {
    private class Counting : SpanExporter {
        val spans = AtomicInteger()

        override fun export(batch: Collection<SpanData>): CompletableResultCode {
            spans.addAndGet(batch.size)
            return CompletableResultCode.ofSuccess()
        }

        override fun flush(): CompletableResultCode = CompletableResultCode.ofSuccess()

        override fun shutdown(): CompletableResultCode = CompletableResultCode.ofSuccess()
    }

    @Test
    fun `non-blocking threads that end spans at the same time pass BlockHound`() {
        val exporter = Counting()
        val processor = BatchSpanProcessor.builder(exporter).build()
        val scheduler = Schedulers.newParallel("span-queue", THREADS)

        OtelTracing(OtelTracing.provider(Resource.empty(), Sampler.alwaysOn(), processor), 5.seconds).use { tracing ->
            tracing.warmUp()
            Flux
                .range(0, THREADS)
                .flatMap({
                    Mono.fromRunnable<Void> { repeat(TRACES) { oneTrace(tracing) } }.subscribeOn(scheduler)
                }, THREADS)
                .blockLast(Duration.ofMinutes(1))
        }

        scheduler.dispose()
        assertTrue(exporter.spans.get() > 0)
    }

    private fun oneTrace(tracing: OtelTracing) {
        val trace = tracing.begin("GET", "http", null)
        trace.begin(Stage.Authentication(AuthScope.TEAM)).end(StageResult(Ending.Passed))
        trace.end(ServerResult(200, null, null, null, null, disconnected = false))
    }

    private companion object {
        const val THREADS = 8
        const val TRACES = 50_000
    }
}
