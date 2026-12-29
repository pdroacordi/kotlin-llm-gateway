package io.github.pdroacordi.llmgateway.gateway.infra.redis

import io.github.pdroacordi.llmgateway.gateway.core.ratelimit.Admission
import io.github.pdroacordi.llmgateway.gateway.core.ratelimit.LimitKind
import io.github.pdroacordi.llmgateway.gateway.core.ratelimit.LimitState
import io.github.pdroacordi.llmgateway.gateway.core.ratelimit.TeamLimits
import io.lettuce.core.RedisFuture
import io.lettuce.core.RedisNoScriptException
import io.lettuce.core.ScriptOutputType
import kotlinx.coroutines.reactor.awaitSingle
import reactor.core.publisher.Mono
import reactor.core.scheduler.Schedulers
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeoutException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.toJavaDuration

/** What must fit, and what is then added; a negative number gives back. */
data class BucketStep(
    val needRequests: Long = 0,
    val needTokens: Long = 0,
    val addRequests: Long = 0,
    val addTokens: Long = 0,
)

/** `redis/rate_limit.lua`: reads, decides and writes in one step on Redis. */
class RateLimitScript(
    private val connection: RedisConnection,
    private val timeout: Duration,
) {
    /**
     * Throws when Redis does not answer within the timeout; the step may then have been applied. The deadline is
     * Reactor's, because `withTimeout` resumes where BlockHound does not look
     * (docs/knowledge/bugs/team-store-timeout-resumes-on-default-executor.md).
     */
    @Suppress("SpreadOperator") // The driver takes varargs; six short strings are copied.
    suspend fun run(
        key: String,
        limits: TeamLimits,
        step: BucketStep,
    ): Admission {
        val keys = arrayOf(key)
        val arguments = arguments(limits, step)
        val reply =
            Mono
                .fromFuture({ outcome(connection.commands().evalsha(SHA, OUTPUT, keys, *arguments)) }, true)
                // Safe to repeat: the script did not run.
                .flatMap { first ->
                    if (first.failure is RedisNoScriptException) {
                        Mono.fromFuture({ outcome(connection.commands().eval(TEXT, OUTPUT, keys, *arguments)) }, true)
                    } else {
                        Mono.just(first)
                    }
                }.timeout(timeout.toJavaDuration())
                .doOnError(TimeoutException::class.java) { connection.timedOut() }
                // Off the one thread that reads Redis, which would otherwise write every refusal of the process.
                .publishOn(Schedulers.parallel())
                .awaitSingle()
        return admission(limits, reply.getOrThrow())
    }

    // The deadline does not cancel the command: its late answer tells a slow Redis from one that vanished.
    private fun outcome(command: RedisFuture<List<Any?>>): CompletableFuture<Outcome<List<Any?>>> =
        Outcome.of(command).whenComplete { outcome, _ -> if (outcome.isAnswer) connection.heard() }

    private fun arguments(
        limits: TeamLimits,
        step: BucketStep,
    ): Array<String> =
        arrayOf(
            (limits.requests?.value ?: 0).toString(),
            (limits.tokens?.value ?: 0).toString(),
            step.needRequests.toString(),
            step.needTokens.toString(),
            step.addRequests.toString(),
            step.addTokens.toString(),
        )

    private fun admission(
        limits: TeamLimits,
        reply: List<Any?>,
    ): Admission {
        val numbers = reply.map { checkNotNull(it as? Long) { "The rate limit script did not return a number" } }
        check(numbers.size == REPLY_SIZE) { "The rate limit script returned ${numbers.size} numbers" }
        val requests = Bucket(numbers.subList(REQUESTS_AT, TOKENS_AT))
        val tokens = Bucket(numbers.subList(TOKENS_AT, REPLY_SIZE))
        val requestState = requests.state(limits.requests?.value?.toLong())
        val tokenState = tokens.state(limits.tokens?.value)
        if (numbers.first() == ALLOWED) return Admission.Admitted(requestState, tokenState)
        val by = if (tokens.wait > requests.wait) LimitKind.TOKENS else LimitKind.REQUESTS
        return Admission.Refused(by, maxOf(tokens.wait, requests.wait), requestState, tokenState)
    }

    /** Remaining, reset and wait, as the script returns them. */
    private class Bucket(
        private val numbers: List<Long>,
    ) {
        val wait: Duration get() = numbers.last().milliseconds

        fun state(limit: Long?): LimitState? = limit?.let { LimitState(it, numbers[0], numbers[1].milliseconds) }
    }

    private companion object {
        val OUTPUT = ScriptOutputType.MULTI
        const val ALLOWED = 1L
        const val REQUESTS_AT = 1
        const val TOKENS_AT = 4
        const val REPLY_SIZE = 7
        val TEXT: String =
            checkNotNull(RateLimitScript::class.java.getResource("/redis/rate_limit.lua")) { "No rate_limit.lua" }
                .readText()

        // The name Redis gives a cached script.
        val SHA: String =
            HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").digest(TEXT.encodeToByteArray()))
    }
}
