package io.github.pdroacordi.llmgateway.gateway.infra.redis

import org.slf4j.Logger
import java.util.concurrent.atomic.AtomicBoolean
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
) {
    private val unchecked = AtomicLong()
    private val chargesLost = AtomicLong()
    private val lastWarning = AtomicReference<TimeMark?>()
    private val lastError = AtomicReference<TimeMark?>()
    private val recoveryIsNews = AtomicBoolean()

    fun admissionFailed(failure: Exception) {
        unchecked.incrementAndGet()
        report(failure)
    }

    fun chargeFailed(failure: Exception) {
        chargesLost.incrementAndGet()
        report(failure)
    }

    /** Said once: repeated failures with no call behind them take nothing from anyone. */
    fun warmUpFailed(failure: Exception) {
        if (lastWarning.get() == null) report(failure)
    }

    fun answered() {
        // The read first: a compare-and-set on every call would contend for nothing.
        if (recoveryIsNews.get() && recoveryIsNews.compareAndSet(true, false)) {
            log.info(
                "Rate limits enforced again: unchecked={} chargesLost={}",
                unchecked.getAndSet(0),
                chargesLost.getAndSet(0),
            )
        }
    }

    // The class only: a message can quote an address or a command.
    private fun report(failure: Exception) {
        val cause = failure.javaClass.simpleName
        if (FailureCause.of(failure) == FailureCause.BUG) {
            if (lastError.takeTurn()) log.error("Rate limits not enforced because of a bug: cause={}", cause)
        } else if (lastWarning.takeTurn()) {
            log.warn(
                "Rate limits not enforced: cause={} unchecked={} chargesLost={}",
                cause,
                unchecked.getAndSet(0),
                chargesLost.getAndSet(0),
            )
            recoveryIsNews.set(true)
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
