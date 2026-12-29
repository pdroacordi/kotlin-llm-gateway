package io.github.pdroacordi.llmgateway.gateway.infra.redis

import io.github.pdroacordi.llmgateway.gateway.core.cache.CacheKey
import io.github.pdroacordi.llmgateway.gateway.core.cache.CacheRead
import io.github.pdroacordi.llmgateway.gateway.core.cache.CacheTtl
import io.github.pdroacordi.llmgateway.gateway.core.cache.ResponseCachePort
import io.github.pdroacordi.llmgateway.gateway.core.error.ResponseCacheUnavailable
import io.github.pdroacordi.llmgateway.gateway.core.team.StoreResult
import io.github.pdroacordi.llmgateway.gateway.core.team.TeamId
import io.lettuce.core.ScanArgs
import io.lettuce.core.ScanCursor
import io.lettuce.core.SetArgs
import io.lettuce.core.api.async.RedisAsyncCommands
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.util.concurrent.CompletionStage
import java.util.concurrent.TimeoutException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * One string per entry, on a connection of its own: Redis answers a connection in order, so a large reply would hold
 * back the rate limiter's answers. A failed read is a miss (ADR-027).
 */
class RedisResponseCache(
    private val connection: RedisConnection<ByteArray>,
    private val lookupTimeout: Duration,
    private val time: TimeSource = TimeSource.Monotonic,
) : ResponseCachePort {
    private val outage = OutageLog(time, log, LINES)

    /** Opens the connection and reads once, so that the first call pays for neither. False: not yet. */
    @Suppress("TooGenericExceptionCaught", "SuspendFunSwallowedCancellation")
    suspend fun warmUp(): Boolean =
        try {
            connection.open()
            read(WARM_UP_KEY)
            true
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            outage.warmUpFailed(failure)
            false
        }

    override suspend fun find(key: CacheKey): CacheRead =
        attempt({ read(name(key)) }) { failure ->
            outage.callFailed(failure)
            CacheRead.Unavailable
        }

    private suspend fun read(name: String): CacheRead =
        ask(lookupTimeout) { commands ->
            commands.get(name).thenApply { bytes -> if (bytes == null) CacheRead.Absent else CacheRead.Found(bytes) }
        }

    override suspend fun store(
        key: CacheKey,
        bytes: ByteArray,
        ttl: CacheTtl,
    ): Boolean =
        attempt({
            send(STORE_TIMEOUT) { it.set(name(key), bytes, SetArgs.Builder.ex(ttl.seconds.toLong())) }
            outage.answered()
            true
        }) { failure ->
            outage.writeFailed(failure)
            false
        }

    // SCAN gives every key that is there from the start to the end. The version is a wildcard: an operator who deletes
    // a team's data means the entries of every version.
    override suspend fun deleteAll(team: TeamId): StoreResult<Long> {
        val start = time.markNow()
        val every = ScanArgs.Builder.matches("$PREFIX*:{$team}:*").limit(SCAN_COUNT)
        var deleted = 0L
        return attempt({
            var cursor = ScanCursor.INITIAL
            do {
                val at = cursor
                val page = ask(left(start)) { it.scan(at, every) }
                if (page.keys.isNotEmpty()) deleted += unlink(page.keys, left(start))
                cursor = page
            } while (!page.isFinished)
            StoreResult.Ok(deleted)
        }) { failure ->
            // An operator's own call: a line each is what the log is for.
            log.warn(
                "Team cache not fully deleted: team={} deleted={} cause={}",
                team,
                deleted,
                failure.javaClass.simpleName,
            )
            StoreResult.Failed(ResponseCacheUnavailable)
        }
    }

    @Suppress("SpreadOperator") // The driver takes varargs, on an operator's rare call.
    private suspend fun unlink(
        keys: List<String>,
        timeout: Duration,
    ): Long = ask(timeout) { it.unlink(*keys.toTypedArray()) }

    private fun left(start: TimeMark): Duration =
        (DELETE_TIMEOUT - start.elapsedNow()).also { if (!it.isPositive()) throw TimeoutException() }

    private suspend fun <T : Any> ask(
        timeout: Duration,
        command: (RedisAsyncCommands<String, ByteArray>) -> CompletionStage<T>,
    ): T = send(timeout, command).also { outage.readAnswered() }

    private suspend fun <T : Any> send(
        timeout: Duration,
        command: (RedisAsyncCommands<String, ByteArray>) -> CompletionStage<T>,
    ): T = connection.answer(connection.send(command), timeout).getOrThrow()

    // ensureActive rethrows this coroutine's own cancellation. A CancellationException from elsewhere, as from a
    // connection that closes, is a failure like any other.
    @Suppress("TooGenericExceptionCaught", "SuspendFunSwallowedCancellation")
    private suspend inline fun <T> attempt(
        block: () -> T,
        onFailure: (Exception) -> T,
    ): T =
        try {
            block()
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            onFailure(failure)
        }

    private companion object {
        const val PREFIX = "llmgw:cache:"

        /** Raised with the key's encoding, the entry's form, or what an adapter sends or reads for the same call. */
        const val VERSION = "v1"
        const val WARM_UP_KEY = "$PREFIX$VERSION:{warm-up}"
        const val SCAN_COUNT = 1000L
        val STORE_TIMEOUT = 1.seconds
        val DELETE_TIMEOUT = 30.seconds
        val log: Logger = LoggerFactory.getLogger(RedisResponseCache::class.java)

        // A write that timed out may have been applied, so none is called lost.
        val LINES =
            OutageLog.Lines(
                down = "Response cache not answering: cause={} lookups={} writesNotConfirmed={}",
                bug = "Response cache not answering because of a bug: cause={}",
                up = "Response cache answering again: lookups={} writesNotConfirmed={}",
            )

        // The braces are a Cluster hash tag: every entry of a team shares a slot.
        fun name(key: CacheKey): String = "$PREFIX$VERSION:{${key.team}}:${key.digest}"
    }
}
