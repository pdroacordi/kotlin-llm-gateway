package io.github.pdroacordi.llmgateway.gateway.infra.ledger

import io.github.pdroacordi.llmgateway.gateway.core.cost.UsageEvent
import io.github.pdroacordi.llmgateway.gateway.core.cost.UsageLedgerPort
import io.github.pdroacordi.llmgateway.gateway.core.cost.UsageSink
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import kotlin.time.Duration
import kotlin.time.TimeSource

data class BufferedUsageSinkConfig(
    /** Events held in memory, besides the batch being written. */
    val capacity: Int,
    /** What the last writes may add to a shutdown. */
    val shutdownTimeout: Duration,
)

/**
 * A bounded queue in front of [ledger] and one coroutine that writes it in batches, one append at a time (ADR-010).
 * An outage is retried for as long as it lasts; an event is lost only for a [LossReason], and every loss is counted.
 */
class BufferedUsageSink(
    ledger: UsageLedgerPort,
    private val config: BufferedUsageSinkConfig,
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
    time: TimeSource = TimeSource.Monotonic,
) : UsageSink,
    AutoCloseable {
    private val counts = SinkCounts(time, log)

    // The callback gets each event still queued when the writer ends early.
    private val events = Channel<UsageEvent>(config.capacity) { counts.unwritten(1) }

    @Volatile
    private var stopping = false

    private val writer =
        CoroutineScope(SupervisorJob() + dispatcher + CoroutineExceptionHandler { _, fatal -> stopped(fatal) })
            .launch { LedgerWriter(ledger, counts, time, log).write(events) }

    override fun record(event: UsageEvent) {
        counts.recorded.incrementAndGet()
        // Before the send, or the writer could settle the event first.
        counts.waiting.incrementAndGet()
        val sent = events.trySend(event)
        if (sent.isSuccess) return
        counts.waiting.decrementAndGet()
        val lost = counts.of(if (sent.isClosed) LossReason.CLOSED else LossReason.BUFFER_FULL)
        lost.add(1)
        // The writer has ended or may not look again. Without a stop an Error ended it and the process goes on, so the
        // limit on lines stays; the calls in flight at a stop bound them by themselves.
        if (sent.isClosed || stopping) lost.report(now = stopping)
    }

    fun stats(): UsageSinkStats = counts.stats()

    /** Blocks for at most the shutdown timeout, so it is for a shutdown thread only. */
    override fun close() {
        runBlocking { stop() }
    }

    internal suspend fun stop() {
        // First: a loss that does not see it is counted before the last report below.
        stopping = true
        events.close()
        withTimeoutOrNull(config.shutdownTimeout) { writer.join() } ?: writer.cancelAndJoin()
        counts.reportLosses(now = true)
    }

    private fun stopped(fatal: Throwable) {
        log.error("Usage ledger writer stopped until a restart: every event from now on is lost", fatal)
    }

    private companion object {
        val log: Logger = LoggerFactory.getLogger(BufferedUsageSink::class.java)
    }
}
