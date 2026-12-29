package io.github.pdroacordi.llmgateway.gateway.core.cache

import io.github.pdroacordi.llmgateway.gateway.core.team.StoreResult
import io.github.pdroacordi.llmgateway.gateway.core.team.TeamId

/** The stored form of a reply, which the store sees only as bytes. */
interface CachedReplyCodec {
    fun encode(reply: CachedReply): ByteArray

    /** Null for anything that is not an entry of this version. Never throws. */
    fun decode(bytes: ByteArray): CachedReply?
}

sealed interface CacheRead {
    class Found(
        val bytes: ByteArray,
    ) : CacheRead

    data object Absent : CacheRead

    /** No answer in time. The call goes on as a miss. */
    data object Unavailable : CacheRead
}

/** Never throws for an outage. */
interface ResponseCachePort {
    suspend fun find(key: CacheKey): CacheRead

    /** Replaces an entry. False: not known to be stored, which it may be. */
    suspend fun store(
        key: CacheKey,
        bytes: ByteArray,
        ttl: CacheTtl,
    ): Boolean

    /** The number deleted. After a failure part may be deleted, and repeating is safe. */
    suspend fun deleteAll(team: TeamId): StoreResult<Long>
}

fun interface ReplyWrites {
    /** Does not suspend, block or throw. What it cannot take is dropped and counted. */
    fun offer(
        key: CacheKey,
        reply: CachedReply,
        ttl: CacheTtl,
    )
}
