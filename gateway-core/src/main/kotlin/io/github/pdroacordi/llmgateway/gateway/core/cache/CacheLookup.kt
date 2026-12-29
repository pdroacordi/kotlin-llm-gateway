package io.github.pdroacordi.llmgateway.gateway.core.cache

import io.github.pdroacordi.llmgateway.gateway.core.chat.Deployment
import kotlin.time.Duration

/**
 * What the client asked for one request. [maxAge] zero: do not answer from the cache. [ttl] is for storing this reply;
 * null, or more than the team's: the team's.
 */
data class CacheDirectives(
    val maxAge: Duration? = null,
    val store: Boolean = true,
    val ttl: CacheTtl? = null,
)

/** Where a new reply goes. The key is for [deployment]'s provider and model, and no other's reply may take it. */
data class CacheSlot(
    val key: CacheKey,
    val ttl: CacheTtl,
    val deployment: Deployment,
)

sealed interface CacheLookup {
    /** The team has no cache; nothing was asked. */
    data object Off : CacheLookup

    data class Hit(
        val reply: CachedReply,
        val age: Duration,
    ) : CacheLookup

    /** [slot] null: the reply is not to be stored. */
    data class Miss(
        val slot: CacheSlot?,
    ) : CacheLookup

    /** Not read, by the client's directive or because of the request. [slot] as in [Miss]. */
    data class Bypassed(
        val slot: CacheSlot?,
    ) : CacheLookup
}

/** What the client is told about a reply that came from the provider, for a team with the cache on. */
enum class CacheStatus {
    MISS,
    BYPASS,
}

/** All but [HIT] are a miss to the client. */
enum class CacheOutcome {
    HIT,
    MISS,

    /** Older than `max-age` or than the team's lifetime now. */
    EXPIRED,

    /** Not an entry this version can read. */
    CORRUPT,

    /** The store gave no answer in time. */
    UNAVAILABLE,
}

/** For the trace. [age] only on a hit. */
data class CacheFinding(
    val outcome: CacheOutcome,
    val age: Duration? = null,
)
