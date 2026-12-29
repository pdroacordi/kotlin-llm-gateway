package io.github.pdroacordi.llmgateway.gateway.core.ratelimit

import io.github.pdroacordi.llmgateway.gateway.core.chat.TokenCount
import io.github.pdroacordi.llmgateway.gateway.core.team.TeamId
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

/** The fake of [RateLimiterPort]: the arithmetic of `rate_limit.lua`, proved equal to it by [RateLimiterContract]. */
class InMemoryRateLimiter(
    time: TimeSource = TimeSource.Monotonic,
) : RateLimiterPort {
    data class Charge(
        val team: TeamId,
        val tokens: Long,
    )

    /** A level and its own time, so a call that does not name the limit leaves both. */
    private data class Level(
        val used: Double,
        val at: Long,
    )

    private class Use(
        var requests: Level? = null,
        var tokens: Level? = null,
    )

    private class Bucket(
        val limit: Long,
        val used: Double,
        val after: Double,
        val wait: Long,
    ) {
        /** What is stored after a step: a refusal changes only a time that is ahead of the clock. */
        fun next(
            saved: Level?,
            allowed: Boolean,
            now: Long,
        ): Level? {
            val ahead = saved != null && saved.at > now
            return if (limit == 0L || !(allowed || ahead)) saved else Level(stored(if (allowed) after else used), now)
        }

        private fun stored(level: Double): Double = round(level / ROUNDING) * ROUNDING

        fun state(taken: Boolean): LimitState? {
            if (limit == 0L) return null
            val level = if (taken) after else used
            val remaining = max(0.0, floor(limit - level + ROUNDING)).toLong()
            return LimitState(limit, remaining, ceil(level * WINDOW_MS / limit).toLong().milliseconds)
        }
    }

    private val start = time.markNow()
    private val teams = HashMap<TeamId, Use>()
    private val charged = CopyOnWriteArrayList<Charge>()
    private val asked = AtomicInteger()

    /** False makes every operation answer as an outage does. */
    @Volatile
    var available: Boolean = true

    /** Runs before each admission is decided: a wait, or a hop to another thread, as a call to Redis has. */
    @Volatile
    var beforeAdmission: suspend () -> Unit = {}

    /** Admissions asked for, refused and unchecked ones included. */
    val admissions: Int get() = asked.get()

    val charges: List<Charge> get() = charged.toList()

    override suspend fun admit(
        team: TeamId,
        limits: TeamLimits,
    ): Admission {
        asked.incrementAndGet()
        beforeAdmission()
        return if (available) take(team, limits, Step(1, 1, 1, 0)) else Admission.Unchecked
    }

    override suspend fun charge(
        team: TeamId,
        limits: TeamLimits,
        tokens: TokenCount,
    ): Boolean {
        if (!available) return false
        charged += Charge(team, tokens.value)
        take(team, limits, Step(0, 0, 0, tokens.value))
        return true
    }

    fun reserve(
        team: TeamId,
        limits: TeamLimits,
        tokens: Long,
    ): Admission = take(team, limits, Step(0, tokens, 0, tokens))

    fun settle(
        team: TeamId,
        limits: TeamLimits,
        difference: Long,
    ) {
        take(team, limits, Step(0, 0, 0, difference))
    }

    private class Step(
        val needRequests: Long,
        val needTokens: Long,
        val addRequests: Long,
        val addTokens: Long,
    )

    @Synchronized
    private fun take(
        team: TeamId,
        limits: TeamLimits,
        step: Step,
    ): Admission {
        val now = start.elapsedNow().inWholeMicroseconds
        val saved = teams.getOrPut(team) { Use() }
        val requestLimit = limits.requests?.value?.toLong() ?: 0
        val requests = bucket(requestLimit, saved.requests, now, step.needRequests, step.addRequests)
        val tokens = bucket(limits.tokens?.value ?: 0, saved.tokens, now, step.needTokens, step.addTokens)
        val allowed = requests.wait == 0L && tokens.wait == 0L
        saved.requests = requests.next(saved.requests, allowed, now)
        saved.tokens = tokens.next(saved.tokens, allowed, now)
        if (allowed) return Admission.Admitted(requests.state(true), tokens.state(true))
        val by = if (tokens.wait > requests.wait) LimitKind.TOKENS else LimitKind.REQUESTS
        val wait = max(requests.wait, tokens.wait).milliseconds
        return Admission.Refused(by, wait, requests.state(false), tokens.state(false))
    }

    private fun bucket(
        limit: Long,
        saved: Level?,
        now: Long,
        need: Long,
        add: Long,
    ): Bucket {
        if (limit == 0L) return Bucket(0, 0.0, 0.0, 0)
        val cap = limit.toDouble() * MAX_WINDOWS
        val elapsed = max(0, now - (saved?.at ?: now)).toDouble()
        val level = max(0.0, min(saved?.used ?: 0.0, cap) - elapsed * limit / WINDOW_US)
        val over = level + need - limit
        val wait = if (need > 0 && over > ROUNDING) ceil(over * WINDOW_MS / limit).toLong() else 0
        return Bucket(limit, level, max(0.0, min(level + add, cap)), wait)
    }

    private companion object {
        const val WINDOW_US = 60_000_000.0
        const val WINDOW_MS = 60_000.0
        const val MAX_WINDOWS = 6
        const val ROUNDING = 1e-6
    }
}
