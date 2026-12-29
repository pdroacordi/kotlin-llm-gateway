package io.github.pdroacordi.llmgateway.gateway.infra.cache

import io.github.pdroacordi.llmgateway.gateway.core.cache.CacheKey
import io.github.pdroacordi.llmgateway.gateway.core.cache.CacheTtl
import io.github.pdroacordi.llmgateway.gateway.core.cache.CachedReply
import io.github.pdroacordi.llmgateway.gateway.core.cache.CachedReplyCodec
import io.github.pdroacordi.llmgateway.gateway.core.cache.ReplyWrites
import io.github.pdroacordi.llmgateway.gateway.core.cache.ResponseCachePort
import io.github.pdroacordi.llmgateway.gateway.core.team.TeamSettingsBook
import io.github.pdroacordi.llmgateway.gateway.infra.ledger.LossCounter
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * Stores replies from a bounded queue and one coroutine, so that no reply waits for it (ADR-CACHE-01-007). Nothing is
 * tried twice: the next miss writes the entry again. What the port cannot do it reports itself.
 */
class BufferedReplyWrites(
    private val port: ResponseCachePort,
    private val codec: CachedReplyCodec,
    private val teams: TeamSettingsBook,
    private val maxEntryBytes: Int,
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val time: TimeSource = TimeSource.Monotonic,
) : ReplyWrites,
    AutoCloseable {
    private class Write(
        val key: CacheKey,
        val reply: CachedReply,
        val ttl: CacheTtl,
        val since: TimeMark,
    )

    private val offered = AtomicLong()
    private val stored = AtomicLong()
    private val waiting = AtomicLong()
    private val dropped = ReplyDrop.entries.associateWith { AtomicLong() }

    @Volatile
    private var lastBug = ""
    private val bugs =
        LossCounter(time) { lost, _ ->
            log.error("Replies not cached because of a bug: cause={} replies={}", lastBug, lost)
        }

    // The callback gets each reply still queued when the queue is cancelled.
    private val queue = Channel<Write>(CAPACITY) { settle(ReplyDrop.SHUTDOWN) }

    private val writer =
        CoroutineScope(SupervisorJob() + dispatcher + CoroutineExceptionHandler { _, fatal -> stopped(fatal) })
            .launch { write() }

    override fun offer(
        key: CacheKey,
        reply: CachedReply,
        ttl: CacheTtl,
    ) {
        offered.incrementAndGet()
        // Before the queue, which is so bounded in bytes too.
        if (!reply.mayFitIn(maxEntryBytes)) {
            drop(ReplyDrop.TOO_LARGE)
            return
        }
        // Before the send, or the writer could settle the reply first.
        waiting.incrementAndGet()
        val sent = queue.trySend(Write(key, reply, ttl, time.markNow()))
        if (!sent.isSuccess) settle(if (sent.isClosed) ReplyDrop.SHUTDOWN else ReplyDrop.BUFFER_FULL)
    }

    fun stats(): ReplyWriteStats =
        ReplyWriteStats(offered.get(), stored.get(), waiting.get(), dropped.mapValues { it.value.get() })

    /** Waits for nothing: an entry is not worth the time of a shutdown. */
    override fun close() {
        queue.cancel()
        writer.cancel()
    }

    private suspend fun write() {
        try {
            for (next in queue) {
                var drop: ReplyDrop? = ReplyDrop.SHUTDOWN
                try {
                    drop = written(next)
                } finally {
                    settle(drop)
                }
            }
        } finally {
            queue.cancel()
        }
    }

    // ensureActive rethrows this coroutine's own cancellation; a CancellationException from elsewhere is a failure.
    @Suppress("TooGenericExceptionCaught", "SuspendFunSwallowedCancellation")
    private suspend fun written(write: Write): ReplyDrop? =
        try {
            store(write)
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            // The class only: a message can quote the reply.
            lastBug = failure.javaClass.name
            bugs.add(1)
            bugs.report()
            ReplyDrop.FAILED
        }

    /** Null when it is stored. */
    private suspend fun store(write: Write): ReplyDrop? {
        val bytes = codec.encode(write.reply)
        // Asked last: the team may have turned its cache off, and the operator deleted its entries, since the offer.
        val lifetime = teams.cacheTtl(write.key.team)
        val left = lifetime?.let { minOf(write.ttl, it).after(write.since.elapsedNow()) }
        return when {
            bytes.size > maxEntryBytes -> ReplyDrop.TOO_LARGE
            lifetime == null -> ReplyDrop.TURNED_OFF
            left == null -> ReplyDrop.EXPIRED
            port.store(write.key, bytes, left) -> null
            else -> ReplyDrop.FAILED
        }
    }

    // Whole seconds of the wait, or a lifetime of 1 s would never be stored. It is exceeded by less than a second.
    private fun CacheTtl.after(wait: Duration): CacheTtl? = CacheTtl.ofOrNull(seconds - wait.inWholeSeconds)

    /** One reply leaves the queue: stored when [drop] is null. */
    private fun settle(drop: ReplyDrop?) {
        waiting.decrementAndGet()
        if (drop == null) stored.incrementAndGet() else drop(drop)
    }

    private fun drop(why: ReplyDrop) {
        dropped.getValue(why).incrementAndGet()
    }

    private fun stopped(fatal: Throwable) {
        log.error("Replies are not cached until a restart: the writer stopped", fatal)
    }

    private companion object {
        const val CAPACITY = 64
        val log: Logger = LoggerFactory.getLogger(BufferedReplyWrites::class.java)
    }
}
