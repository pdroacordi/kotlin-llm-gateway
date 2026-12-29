package io.github.pdroacordi.llmgateway.gateway.infra.ratelimit

import io.github.pdroacordi.llmgateway.gateway.core.chat.TokenCount
import io.github.pdroacordi.llmgateway.gateway.core.chat.Usage
import io.github.pdroacordi.llmgateway.gateway.core.cost.UsageEvent
import io.github.pdroacordi.llmgateway.gateway.core.ratelimit.TeamRateLimiter
import io.github.pdroacordi.llmgateway.gateway.core.team.TeamId
import io.github.pdroacordi.llmgateway.gateway.infra.ledger.LossCounter
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * Charges each call's tokens to its team after the call, from a bounded queue and one coroutine, so that no reply waits
 * for it. A charge is asked for once: a lost one loosens a limit for a minute (ADR-RL-01-002).
 */
class BufferedTokenCharges(
    private val limiter: TeamRateLimiter,
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
    time: TimeSource = TimeSource.Monotonic,
) : AutoCloseable {
    private class Charge(
        val team: TeamId,
        val tokens: Long,
    )

    private val recorded = AtomicLong()
    private val charged = AtomicLong()
    private val waiting = AtomicLong()
    private val losses =
        ChargeLoss.entries.associateWith { reason ->
            LossCounter(time) { lost, sinceStart ->
                if (reason == ChargeLoss.FAILED) {
                    // Said once, at the stop, and mostly about earlier outages. Redis may have applied some of them.
                    log.warn("Token charges not confirmed by Redis since the start: calls={}", sinceStart)
                } else {
                    log.warn("Token charges lost: reason={} lost={} sinceStart={}", reason.label, lost, sinceStart)
                }
            }
        }

    // The callback gets each charge still queued when the writer ends early.
    private val queue = Channel<Charge>(CAPACITY) { settle(1, ChargeLoss.SHUTDOWN) }

    @Volatile
    private var stopping = false

    private val writer =
        CoroutineScope(SupervisorJob() + dispatcher + CoroutineExceptionHandler { _, fatal -> stopped(fatal) })
            .launch { write() }

    /** Does not suspend, block or throw, as `UsageSink` asks. */
    fun record(event: UsageEvent) {
        val usage = event.usage
        val team = event.call.team
        if (usage != null && limiter.hasTokenLimit(team)) enqueue(Charge(team, usage.tokens()))
    }

    private fun enqueue(charge: Charge) {
        recorded.incrementAndGet()
        // Before the send, or the writer could settle the charge first.
        waiting.incrementAndGet()
        val sent = queue.trySend(charge)
        if (sent.isSuccess) return
        val reason = if (sent.isClosed) ChargeLoss.CLOSED else ChargeLoss.BUFFER_FULL
        settle(1, reason)
        losses.getValue(reason).report(now = stopping)
    }

    fun stats(): TokenChargeStats =
        TokenChargeStats(recorded.get(), charged.get(), waiting.get(), losses.mapValues { it.value.count })

    /** Blocks for at most a second, so it is for a shutdown thread only. */
    override fun close() {
        runBlocking { stop() }
    }

    internal suspend fun stop() {
        // First: a loss that does not see it is counted before the last report below.
        stopping = true
        queue.close()
        withTimeoutOrNull(SHUTDOWN_TIMEOUT) { writer.join() } ?: writer.cancelAndJoin()
        // FAILED too: the limiter's own line comes once a minute, and the process ends before the next one.
        losses.values.forEach { it.report(now = true) }
    }

    private suspend fun write() {
        try {
            for (first in queue) charge(waitingWith(first))
        } finally {
            // After a normal end nothing is queued, and this does nothing.
            queue.cancel()
        }
    }

    private fun waitingWith(first: Charge): Map<TeamId, List<Charge>> {
        val batch = mutableListOf(first)
        while (batch.size < CAPACITY) batch += queue.tryReceive().getOrNull() ?: break
        return batch.groupBy { it.team }
    }

    private suspend fun charge(batch: Map<TeamId, List<Charge>>) {
        val left = batch.toMutableMap()
        try {
            batch.forEach { (team, charges) ->
                val applied = applied(team, TokenCount(charges.sumOf { it.tokens }))
                left -= team
                settle(charges.size, if (applied) null else ChargeLoss.FAILED)
            }
        } finally {
            left.values.forEach { settle(it.size, ChargeLoss.SHUTDOWN) }
        }
    }

    // ensureActive rethrows this coroutine's own cancellation; a CancellationException from elsewhere is a failure.
    @Suppress("TooGenericExceptionCaught", "SuspendFunSwallowedCancellation")
    private suspend fun applied(
        team: TeamId,
        tokens: TokenCount,
    ): Boolean =
        try {
            limiter.charge(team, tokens)
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            // The limiter logs an outage itself and throws only for a bug.
            log.error("Token charge failed because of a bug: cause={}", failure.javaClass.name)
            false
        }

    /** [calls] leave the queue: charged when [loss] is null. */
    private fun settle(
        calls: Int,
        loss: ChargeLoss?,
    ) {
        waiting.addAndGet(-calls.toLong())
        if (loss == null) charged.addAndGet(calls.toLong()) else losses.getValue(loss).add(calls.toLong())
    }

    private fun stopped(fatal: Throwable) {
        log.error("Token charging stopped until a restart: token limits no longer hold", fatal)
    }

    internal companion object {
        const val CAPACITY = 10_000
        private val SHUTDOWN_TIMEOUT = 1.seconds

        // Far past the debt cap of the largest limit, and small enough that a full queue of them fits in a Long.
        private const val MAX_TOKENS = 100_000_000_000L
        private val log: Logger = LoggerFactory.getLogger(BufferedTokenCharges::class.java)

        private fun Usage.tokens(): Long =
            inputTokens.value.coerceAtMost(MAX_TOKENS) + outputTokens.value.coerceAtMost(MAX_TOKENS)
    }
}
