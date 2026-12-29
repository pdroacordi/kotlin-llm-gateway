package io.github.pdroacordi.llmgateway.gateway.core.cache

import io.github.pdroacordi.llmgateway.gateway.core.chat.ChatCall
import io.github.pdroacordi.llmgateway.gateway.core.chat.Deployment
import io.github.pdroacordi.llmgateway.gateway.core.chat.ProviderResult
import io.github.pdroacordi.llmgateway.gateway.core.chat.Usage
import io.github.pdroacordi.llmgateway.gateway.core.team.TeamSettingsBook
import io.github.pdroacordi.llmgateway.gateway.core.trace.Ending
import io.github.pdroacordi.llmgateway.gateway.core.trace.RequestTrace
import io.github.pdroacordi.llmgateway.gateway.core.trace.Stage
import io.github.pdroacordi.llmgateway.gateway.core.trace.StageResult
import io.github.pdroacordi.llmgateway.gateway.core.trace.stage
import java.time.Clock
import java.util.concurrent.atomic.LongAdder
import kotlin.enums.EnumEntries
import kotlin.time.Duration
import kotlin.time.Duration.Companion.ZERO
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toKotlinDuration

/** Since the process began. A reply kept out by the client's directive is not in [notStored]. */
data class CacheStats(
    val lookups: Map<CacheOutcome, Long>,
    val bypassed: Long,
    val notStored: Map<NotStored, Long>,
)

/** The exact cache of one gateway: who may read, what may be stored, and for how long (ADR-027). */
class ResponseCache(
    private val teams: TeamSettingsBook,
    private val keys: CacheKeys,
    private val port: ResponseCachePort,
    private val codec: CachedReplyCodec,
    private val writes: ReplyWrites,
    private val clock: Clock,
) {
    private val lookups = Tally(CacheOutcome.entries)
    private val notStored = Tally(NotStored.entries)
    private val bypassed = LongAdder()

    /** An outage is a miss. [call] holds the deployment the provider call will use if there is no hit. */
    suspend fun lookup(
        call: ChatCall,
        directives: CacheDirectives,
        trace: RequestTrace,
    ): CacheLookup {
        val lifetime = teams.cacheTtl(call.team)
        return when {
            lifetime == null -> CacheLookup.Off
            !call.request.isCacheable() -> bypassed(slot = null)
            else -> lookup(keys.of(call), call.deployment, lifetime, directives, trace)
        }
    }

    private suspend fun lookup(
        key: CacheKey,
        deployment: Deployment,
        lifetime: CacheTtl,
        directives: CacheDirectives,
        trace: RequestTrace,
    ): CacheLookup {
        val ttl = minOf(lifetime, directives.ttl ?: lifetime)
        val slot = CacheSlot(key, ttl, deployment).takeIf { directives.store }
        if (directives.maxAge == ZERO) return bypassed(slot)
        // An entry was stored under the lifetime of its day, which the team may have shortened since.
        val oldest = minOf(directives.maxAge ?: Duration.INFINITE, lifetime.seconds.seconds)
        val found = trace.stage(Stage.CacheLookup, ::stageResult) { read(key, oldest) }
        lookups.add(found.outcome)
        return found.hit ?: CacheLookup.Miss(slot)
    }

    private fun bypassed(slot: CacheSlot?): CacheLookup {
        bypassed.increment()
        return CacheLookup.Bypassed(slot)
    }

    private class Found(
        val outcome: CacheOutcome,
        val hit: CacheLookup.Hit? = null,
    )

    private suspend fun read(
        key: CacheKey,
        oldest: Duration,
    ): Found =
        when (val read = port.find(key)) {
            is CacheRead.Found -> judge(codec.decode(read.bytes), oldest)
            CacheRead.Absent -> Found(CacheOutcome.MISS)
            CacheRead.Unavailable -> Found(CacheOutcome.UNAVAILABLE)
        }

    private fun judge(
        reply: CachedReply?,
        oldest: Duration,
    ): Found {
        if (reply == null) return Found(CacheOutcome.CORRUPT)
        // Negative when the replica that stored it has a clock ahead of this one's.
        val age =
            maxOf(
                ZERO,
                java.time.Duration
                    .between(reply.storedAt, clock.instant())
                    .toKotlinDuration(),
            )
        return if (age > oldest) {
            Found(CacheOutcome.EXPIRED)
        } else {
            Found(CacheOutcome.HIT, CacheLookup.Hit(reply, age))
        }
    }

    private fun stageResult(found: Found): StageResult =
        StageResult(Ending.Passed, cache = CacheFinding(found.outcome, found.hit?.age))

    /** Neither suspends nor throws. [call] is the one [result] answers: a fallback can make it another deployment's. */
    fun offer(
        call: ChatCall,
        lookup: CacheLookup,
        result: ProviderResult.Completed,
    ) {
        val slot =
            when (lookup) {
                is CacheLookup.Miss -> lookup.slot
                is CacheLookup.Bypassed -> lookup.slot
                is CacheLookup.Hit, CacheLookup.Off -> null
            } ?: return
        val usage = result.usage
        val lifetime = teams.cacheTtl(call.team)
        val why = result.unstorable() ?: NotStored.OTHER_MODEL.takeUnless { slot.deployment.answersAs(call.deployment) }
        when {
            why != null -> notStored.add(why)
            lifetime == null -> notStored.add(NotStored.TURNED_OFF)
            usage != null -> writes.offer(slot.key, reply(call, result, usage), minOf(slot.ttl, lifetime))
        }
    }

    private fun Deployment.answersAs(other: Deployment): Boolean = provider == other.provider && model == other.model

    private fun reply(
        call: ChatCall,
        result: ProviderResult.Completed,
        usage: Usage,
    ) = CachedReply(call.deployment, result.completion, usage, clock.instant())

    fun stats(): CacheStats = CacheStats(lookups.counts(), bypassed.sum(), notStored.counts())

    private class Tally<E : Enum<E>>(
        entries: EnumEntries<E>,
    ) {
        private val adders = entries.associateWith { LongAdder() }

        fun add(entry: E) {
            adders.getValue(entry).increment()
        }

        fun counts(): Map<E, Long> = adders.mapValues { it.value.sum() }
    }
}
