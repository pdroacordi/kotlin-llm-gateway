package io.github.pdroacordi.llmgateway.gateway.infra.otel

import io.opentelemetry.exporter.internal.FailedExportException
import io.opentelemetry.sdk.common.CompletableResultCode
import io.opentelemetry.sdk.trace.data.SpanData
import io.opentelemetry.sdk.trace.export.SpanExporter
import org.slf4j.LoggerFactory
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * Reports an outage of the collector as one WARN, at most every 5 minutes however often it recovers, and one INFO on
 * the recovery from an outage it warned about. It stands in for the exporter's own logger, which writes each failure at
 * ERROR, and for the batch processor's; both are off in `application.yaml` (ADR-OBS-01-005). It never sees the spans
 * that a full queue drops, and its lines say so.
 */
internal class ReportingSpanExporter(
    private val delegate: SpanExporter,
    private val time: TimeSource = TimeSource.Monotonic,
) : SpanExporter {
    // Guarded by this: the export worker and the HTTP client's threads complete results, never an event loop.
    private var warnedAt: TimeMark? = null
    private var recoveryIsNews = false
    private var lost = 0L

    @Suppress("TooGenericExceptionCaught")
    override fun export(spans: Collection<SpanData>): CompletableResultCode {
        val count = spans.size
        val result =
            try {
                delegate.export(spans)
            } catch (defect: Throwable) {
                if (!defect.isSurvivable) throw defect
                CompletableResultCode.ofExceptionalFailure(defect)
            }
        return result.whenComplete { if (result.isSuccess) succeeded() else failed(count, result.failureThrowable) }
    }

    override fun flush(): CompletableResultCode = delegate.flush()

    override fun shutdown(): CompletableResultCode = delegate.shutdown()

    @Synchronized
    private fun failed(
        count: Int,
        cause: Throwable?,
    ) {
        lost += count
        val last = warnedAt
        if (last != null && last.elapsedNow() < WARNING_INTERVAL) return
        warnedAt = time.markNow()
        recoveryIsNews = true
        log.warn("Exporting traces fails ({}): {} spans lost since start, $NOT_COUNTED", reason(cause), lost)
    }

    @Synchronized
    private fun succeeded() {
        if (!recoveryIsNews) return
        recoveryIsNews = false
        log.info("Exporting traces works again: {} spans lost since start, $NOT_COUNTED", lost)
    }

    // A status or a class name, never a message: it can quote a response body.
    private fun reason(cause: Throwable?): String {
        val response = (cause as? FailedExportException.HttpExportException)?.response
        val origin = cause?.cause ?: cause
        return when {
            response != null -> "HTTP status ${response.statusCode}"
            origin != null -> origin.javaClass.name
            else -> "no reason given"
        }
    }

    private companion object {
        val WARNING_INTERVAL = 5.minutes
        const val NOT_COUNTED = "queue drops not counted"
        private val log = LoggerFactory.getLogger(ReportingSpanExporter::class.java)
    }
}
