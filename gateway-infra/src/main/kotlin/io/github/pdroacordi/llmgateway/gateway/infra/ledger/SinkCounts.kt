package io.github.pdroacordi.llmgateway.gateway.infra.ledger

import org.slf4j.Logger
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.TimeSource

/** What [BufferedUsageSink.record] and the writer count. Every event leaves [waiting] once, for one other number. */
internal class SinkCounts(
    time: TimeSource,
    log: Logger,
) {
    private val losses =
        LossReason.entries.associateWith { reason ->
            LossCounter(time) { lost, sinceStart ->
                log.error("Usage events lost: reason={} lost={} sinceStart={}", reason.label, lost, sinceStart)
            }
        }

    val recorded = AtomicLong()
    val written = AtomicLong()
    val duplicates = AtomicLong()
    val waiting = AtomicLong()

    fun of(reason: LossReason): LossCounter = losses.getValue(reason)

    /** [events] that waited and that nobody will write now. */
    fun unwritten(events: Int) {
        of(LossReason.SHUTDOWN).add(events.toLong())
        waiting.addAndGet(-events.toLong())
    }

    fun reportLosses(now: Boolean = false) {
        losses.values.forEach { it.report(now) }
    }

    fun stats(): UsageSinkStats =
        UsageSinkStats(
            recorded.get(),
            written.get(),
            duplicates.get(),
            waiting.get(),
            losses.mapValues { it.value.count },
        )
}
