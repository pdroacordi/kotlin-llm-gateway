package io.github.pdroacordi.llmgateway.gateway.infra.ledger

import org.slf4j.Logger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * The events lost for one reason. Any thread counts and reports; neither takes a lock. A success never resets the limit
 * on lines (docs/knowledge/bugs/reporting-span-exporter-logs-every-flap-of-the-collector.md).
 */
internal class LossCounter(
    private val reason: LossReason,
    private val time: TimeSource,
    private val log: Logger,
) {
    private val total = AtomicLong()
    private val reported = AtomicLong()
    private val lastLine = AtomicReference<TimeMark?>()

    val count: Long get() = total.get()

    fun add(events: Long) {
        total.addAndGet(events)
    }

    /**
     * One line for what no line has said yet: at most one a minute, unless [now]. Each loss is in the `lost` of exactly
     * one line, so threads that report together share lines.
     */
    fun report(now: Boolean = false) {
        while (total.get() > reported.get()) {
            val last = lastLine.get()
            val due = now || last == null || last.elapsedNow() >= INTERVAL
            if (!due) return
            if (lastLine.compareAndSet(last, time.markNow())) writeLine()
        }
    }

    private fun writeLine() {
        // Before the total, which only grows, so the difference is never negative.
        val said = reported.get()
        val sinceStart = total.get()
        // Whoever wins the exchange has written these losses; the caller looks again.
        if (sinceStart == said || !reported.compareAndSet(said, sinceStart)) return
        log.error("Usage events lost: reason={} lost={} sinceStart={}", reason.label, sinceStart - said, sinceStart)
    }

    private companion object {
        val INTERVAL = 1.minutes
    }
}
