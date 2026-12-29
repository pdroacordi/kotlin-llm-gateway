package io.github.pdroacordi.llmgateway.gateway.infra.redis

import io.github.pdroacordi.llmgateway.gateway.core.ratelimit.Admission
import io.github.pdroacordi.llmgateway.gateway.core.ratelimit.LimitKind
import io.github.pdroacordi.llmgateway.gateway.core.ratelimit.LimitState
import io.github.pdroacordi.llmgateway.gateway.core.ratelimit.TeamLimits
import io.lettuce.core.RedisNoScriptException
import io.lettuce.core.ScriptOutputType
import reactor.core.publisher.Mono
import java.security.MessageDigest
import java.util.HexFormat
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/** What must fit, and what is then added; a negative number gives back. */
data class BucketStep(
    val needRequests: Long = 0,
    val needTokens: Long = 0,
    val addRequests: Long = 0,
    val addTokens: Long = 0,
)

/** `redis/rate_limit.lua`: reads, decides and writes in one step on Redis. */
class RateLimitScript(
    private val connection: RedisConnection<String>,
    private val timeout: Duration,
) {
    /** Throws when Redis does not answer within the timeout; the step may then have been applied. */
    @Suppress("SpreadOperator") // The driver takes varargs; six short strings are copied.
    suspend fun run(
        key: String,
        limits: TeamLimits,
        step: BucketStep,
    ): Admission {
        val keys = arrayOf(key)
        val arguments = arguments(limits, step)
        val sent =
            connection
                .send { it.evalsha<List<Any?>>(SHA, OUTPUT, keys, *arguments) }
                // Safe to repeat: the script did not run.
                .flatMap { first ->
                    if (first.failure is RedisNoScriptException) {
                        connection.send { it.eval<List<Any?>>(TEXT, OUTPUT, keys, *arguments) }
                    } else {
                        Mono.just(first)
                    }
                }
        return admission(limits, connection.answer(sent, timeout).getOrThrow())
    }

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
