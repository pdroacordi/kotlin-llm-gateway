package io.github.pdroacordi.llmgateway.gateway.core.cache

import io.github.pdroacordi.llmgateway.gateway.core.error.ResponseCacheUnavailable
import io.github.pdroacordi.llmgateway.gateway.core.team.StoreResult
import io.github.pdroacordi.llmgateway.gateway.core.team.TeamId
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/** The fake of [ResponseCachePort]; [ResponseCacheContract] proves it equal to the Redis adapter. */
class InMemoryResponseCache(
    private val time: TimeSource = TimeSource.Monotonic,
) : ResponseCachePort {
    private class Entry(
        val bytes: ByteArray,
        val end: TimeMark,
    )

    private val entries = ConcurrentHashMap<CacheKey, Entry>()
    private val reads = AtomicInteger()

    /** False makes every operation answer as an outage does. */
    @Volatile
    var available: Boolean = true

    /** Runs before each read is answered: a wait, or a hop to another thread, as a call to Redis has. */
    @Volatile
    var beforeRead: suspend () -> Unit = {}

    /** Reads asked for, whatever they gave. */
    val finds: Int get() = reads.get()

    /** The entries that have not expired. */
    val keys: Set<CacheKey> get() = entries.filterValues { !it.end.hasPassedNow() }.keys

    /** What an entry holds, for a test that looks at it. */
    fun bytesOf(key: CacheKey): ByteArray? = entries[key]?.bytes?.copyOf()

    /** Replaces every entry's bytes: a store that lost some of what it was given. */
    fun corrupt(bytes: ByteArray) {
        entries.replaceAll { _, entry -> Entry(bytes, entry.end) }
    }

    fun clear() {
        entries.clear()
    }

    override suspend fun find(key: CacheKey): CacheRead {
        reads.incrementAndGet()
        beforeRead()
        val entry = entries[key]?.takeUnless { it.end.hasPassedNow() }
        return when {
            !available -> CacheRead.Unavailable
            entry == null -> CacheRead.Absent
            else -> CacheRead.Found(entry.bytes.copyOf())
        }
    }

    override suspend fun store(
        key: CacheKey,
        bytes: ByteArray,
        ttl: CacheTtl,
    ): Boolean {
        if (available) entries[key] = Entry(bytes.copyOf(), time.markNow() + ttl.seconds.seconds)
        return available
    }

    override suspend fun deleteAll(team: TeamId): StoreResult<Long> {
        if (!available) return StoreResult.Failed(ResponseCacheUnavailable)
        val own = keys.filter { it.team == team }
        return StoreResult.Ok(own.count { entries.remove(it) != null }.toLong())
    }
}
