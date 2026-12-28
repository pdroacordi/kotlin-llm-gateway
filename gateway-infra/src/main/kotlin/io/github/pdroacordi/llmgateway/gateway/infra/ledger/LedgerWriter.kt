package io.github.pdroacordi.llmgateway.gateway.infra.ledger

import io.github.pdroacordi.llmgateway.gateway.core.cost.UsageEvent
import io.github.pdroacordi.llmgateway.gateway.core.cost.UsageLedgerPort
import io.github.pdroacordi.llmgateway.gateway.core.team.StoreResult
import io.github.pdroacordi.llmgateway.gateway.infra.postgres.sqlState
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import org.slf4j.Logger
import org.springframework.dao.DataAccessException
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/** The one coroutine that writes the queue, so its own state needs no lock. */
internal class LedgerWriter(
    private val ledger: UsageLedgerPort,
    private val counts: SinkCounts,
    private val time: TimeSource,
    private val log: Logger,
) {
    /** Taken from the queue and not settled yet. */
    private var held = 0
    private var failingSince: TimeMark? = null

    /** Until [events] is closed and empty. */
    suspend fun write(events: ReceiveChannel<UsageEvent>) {
        try {
            for (first in events) {
                val batch = mutableListOf(first)
                while (batch.size < MAX_BATCH) batch += events.tryReceive().getOrNull() ?: break
                held = batch.size
                store(batch)
            }
        } finally {
            // After a normal end nothing is held or queued, and this does nothing.
            counts.unwritten(held)
            events.cancel()
            counts.reportLosses()
        }
    }

    // ensureActive rethrows this coroutine's own cancellation. A CancellationException from elsewhere, as from a closed
    // pool, is a failure like any other: rethrown, it would end the writer in silence.
    @Suppress("TooGenericExceptionCaught", "SuspendFunSwallowedCancellation")
    private suspend fun store(batch: List<UsageEvent>) {
        try {
            val inserted = untilReached(batch)
            settle(batch.size)
            counts.written.addAndGet(inserted.toLong())
            counts.duplicates.addAndGet((batch.size - inserted).toLong())
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            if (batch.size > 1) batch.forEach { store(listOf(it)) } else refuse(batch.single(), failure)
        }
        counts.reportLosses()
    }

    /** Repeats the append while the ledger is down. One that timed out may have committed; the key covers that. */
    private suspend fun untilReached(batch: List<UsageEvent>): Int {
        var pause = MIN_PAUSE
        while (true) {
            when (val result = ledger.append(batch)) {
                is StoreResult.Ok -> return result.value
                is StoreResult.Failed -> unreachable()
            }
            counts.reportLosses()
            delay(pause)
            pause = minOf(pause * 2, MAX_PAUSE)
        }
    }

    private fun refuse(
        event: UsageEvent,
        failure: Exception,
    ) {
        settle(1)
        counts.of(LossReason.REFUSED).add(1)
        // The driver's message can quote the row, so the class and SQLSTATE stand in for it.
        log.error(
            "Usage event refused by the ledger: requestId={} callIndex={} cause={} sqlState={}",
            event.call.id.request,
            event.call.id.call.value,
            failure.javaClass.name,
            (failure as? DataAccessException)?.sqlState,
        )
    }

    /** The ledger answered about [count] events. A refusal is an answer too, so an outage is over. */
    private fun settle(count: Int) {
        failingSince?.let {
            failingSince = null
            log.info("Usage ledger appends work again: after={} waiting={}", it.elapsedNow(), counts.waiting.get())
        }
        counts.waiting.addAndGet(-count.toLong())
        held -= count
    }

    private fun unreachable() {
        if (failingSince != null) return
        failingSince = time.markNow()
        log.warn("Usage ledger appends fail, so events wait in memory: waiting={}", counts.waiting.get())
    }

    private companion object {
        /** Events per append. This and the pauses are this project's judgment (COST-02 section 5). */
        const val MAX_BATCH = 500
        val MIN_PAUSE = 100.milliseconds
        val MAX_PAUSE = 5.seconds
    }
}
