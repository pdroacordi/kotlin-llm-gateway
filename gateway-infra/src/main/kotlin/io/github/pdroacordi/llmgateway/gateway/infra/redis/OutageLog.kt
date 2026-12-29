package io.github.pdroacordi.llmgateway.gateway.infra.redis

import org.slf4j.Logger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * At most one WARN a minute for an outage and one ERROR a minute for a bug, however often it recovers, and one INFO on
 * the recovery from an outage it warned about. Any thread calls it, and none takes a lock.
 */
internal class OutageLog(
    private val time: TimeSource,
    private val log: Logger,
    private val lines: Lines,
) {
    /**
     * [down] has the cause and the two counts, [bug] the cause and [up] the two counts: calls that went on without an
     * answer, and writes that Redis did not confirm, since the last line.
     */
    class Lines(
        val down: String,
        val bug: String,
        val up: String,
    )

    private val calls = AtomicLong()
    private val writes = AtomicLong()
    private val lastWarning = AtomicReference<TimeMark?>()
    private val lastError = AtomicReference<TimeMark?>()

    /** What was warned about and has not ended. Of writes outlasts of reads, because a write proves both. */
    private val reported = AtomicReference(Outage.NONE)

    private enum class Outage { NONE, OF_READS, OF_WRITES }

    fun callFailed(failure: Exception) {
        calls.incrementAndGet()
        report(failure)
    }

    fun writeFailed(failure: Exception) {
        writes.incrementAndGet()
        report(failure, Outage.OF_WRITES)
    }

    /** Said once: repeated failures with no call behind them take nothing from anyone. */
    fun warmUpFailed(failure: Exception) {
        if (lastWarning.get() == null) report(failure)
    }

    fun answered() {
        recovered(from = Outage.OF_READS)
        recovered(from = Outage.OF_WRITES)
    }

    private fun recovered(from: Outage) {
        // The read first: a compare-and-set on every call would contend for nothing.
        if (reported.get() == from && reported.compareAndSet(from, Outage.NONE)) {
            log.info(lines.up, calls.getAndSet(0), writes.getAndSet(0))
        }
    }

    /** A read that worked. A Redis that is full still answers reads, so it ends no outage that a write reported. */
    fun readAnswered() = recovered(from = Outage.OF_READS)

    // The class only: a message can quote an address or a command.
    private fun report(
        failure: Exception,
        outage: Outage = Outage.OF_READS,
    ) {
        val cause = failure.javaClass.simpleName
        if (FailureCause.of(failure) == FailureCause.BUG) {
            if (lastError.takeTurn()) log.error(lines.bug, cause)
        } else if (lastWarning.takeTurn()) {
            log.warn(lines.down, cause, calls.getAndSet(0), writes.getAndSet(0))
            reported.accumulateAndGet(outage, ::maxOf)
        }
    }

    private fun AtomicReference<TimeMark?>.takeTurn(): Boolean {
        val last = get()
        return (last == null || last.elapsedNow() >= INTERVAL) && compareAndSet(last, time.markNow())
    }

    private companion object {
        val INTERVAL = 1.minutes
    }
}
