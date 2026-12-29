package io.github.pdroacordi.llmgateway.gateway.infra.redis

import io.github.pdroacordi.llmgateway.gateway.core.chat.TokenCount
import io.github.pdroacordi.llmgateway.gateway.core.ratelimit.Admission
import io.github.pdroacordi.llmgateway.gateway.core.ratelimit.LimitKind
import io.github.pdroacordi.llmgateway.gateway.core.ratelimit.RateLimiterPort
import io.github.pdroacordi.llmgateway.gateway.core.ratelimit.TeamLimits
import io.github.pdroacordi.llmgateway.gateway.core.team.TeamId
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration
import kotlin.time.TimeSource

/** Counts since the start. */
data class RedisRateLimiterStats(
    val allowed: Long,
    val refused: Map<LimitKind, Long>,
    val unchecked: Map<FailureCause, Long>,
    val chargesFailed: Long,
)

/** One bucket per team in Redis, decided by one script. A failure lets the call through (ADR-RL-01-005). */
class RedisRateLimiter(
    private val connection: RedisConnection<String>,
    timeout: Duration,
    time: TimeSource = TimeSource.Monotonic,
) : RateLimiterPort {
    private val script = RateLimitScript(connection, timeout)
    private val outage = OutageLog(time, log, LINES)
    private val allowed = AtomicLong()
    private val refused = LimitKind.entries.associateWith { AtomicLong() }
    private val unchecked = FailureCause.entries.associateWith { AtomicLong() }
    private val chargesFailed = AtomicLong()

    /** Opens the connection and runs the script once, so that the first call pays for neither. False: not yet. */
    @Suppress("TooGenericExceptionCaught", "SuspendFunSwallowedCancellation")
    suspend fun warmUp(): Boolean =
        try {
            connection.open()
            script.run(WARM_UP_KEY, TeamLimits.NONE, BucketStep())
            true
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            outage.warmUpFailed(failure)
            false
        }

    override suspend fun admit(
        team: TeamId,
        limits: TeamLimits,
    ): Admission {
        val admission =
            step(team, limits, ADMIT) { failure ->
                unchecked.getValue(FailureCause.of(failure)).incrementAndGet()
                outage.callFailed(failure)
            }
        if (admission is Admission.Admitted) allowed.incrementAndGet()
        if (admission is Admission.Refused) refused.getValue(admission.by).incrementAndGet()
        return admission
    }

    override suspend fun charge(
        team: TeamId,
        limits: TeamLimits,
        tokens: TokenCount,
    ): Boolean {
        val result =
            step(team, limits, BucketStep(addTokens = tokens.value)) { failure ->
                chargesFailed.incrementAndGet()
                outage.writeFailed(failure)
            }
        return result != Admission.Unchecked
    }

    // ensureActive rethrows this coroutine's own cancellation. A CancellationException from elsewhere, as from a
    // connection that closes, is a failure like any other.
    @Suppress("TooGenericExceptionCaught", "SuspendFunSwallowedCancellation")
    private suspend inline fun step(
        team: TeamId,
        limits: TeamLimits,
        step: BucketStep,
        onFailure: (Exception) -> Unit,
    ): Admission =
        try {
            script.run(key(team), limits, step).also { outage.answered() }
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            onFailure(failure)
            Admission.Unchecked
        }

    fun stats(): RedisRateLimiterStats =
        RedisRateLimiterStats(
            allowed.get(),
            refused.mapValues { it.value.get() },
            unchecked.mapValues { it.value.get() },
            chargesFailed.get(),
        )

    private companion object {
        val ADMIT = BucketStep(needRequests = 1, needTokens = 1, addRequests = 1)
        const val WARM_UP_KEY = "llmgw:rl:{warm-up}"
        val log: Logger = LoggerFactory.getLogger(RedisRateLimiter::class.java)

        val LINES =
            OutageLog.Lines(
                down = "Rate limits not enforced: cause={} unchecked={} chargesLost={}",
                bug = "Rate limits not enforced because of a bug: cause={}",
                up = "Rate limits enforced again: unchecked={} chargesLost={}",
            )

        // The braces are a Cluster hash tag: every key of a team shares a slot.
        fun key(team: TeamId): String = "llmgw:rl:{$team}"
    }
}
