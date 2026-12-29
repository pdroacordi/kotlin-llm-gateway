package io.github.pdroacordi.llmgateway.gateway.core.cache

import java.util.concurrent.CopyOnWriteArrayList

/** Keeps what is offered. */
class RecordingReplyWrites : ReplyWrites {
    data class Offered(
        val key: CacheKey,
        val reply: CachedReply,
        val ttl: CacheTtl,
    )

    val offered = CopyOnWriteArrayList<Offered>()

    override fun offer(
        key: CacheKey,
        reply: CachedReply,
        ttl: CacheTtl,
    ) {
        offered += Offered(key, reply, ttl)
    }
}
