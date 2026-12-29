package io.github.pdroacordi.llmgateway.gateway.app.ratelimit

import io.github.pdroacordi.llmgateway.gateway.app.request.GatewayHeaders
import io.github.pdroacordi.llmgateway.gateway.core.ratelimit.Admission
import io.github.pdroacordi.llmgateway.gateway.core.ratelimit.LimitState
import org.springframework.http.HttpHeaders
import kotlin.time.Duration

/** OpenAI's `x-ratelimit-*` headers: three for each limit that was checked (RL-01 section 4). */
internal object RateLimitHeaders {
    private const val NANOS_PER_MILLI = 1_000_000L
    private const val MILLIS_PER_SECOND = 1_000L
    private const val SECONDS_PER_MINUTE = 60L

    fun write(
        admission: Admission,
        headers: HttpHeaders,
    ) {
        when (admission) {
            is Admission.Admitted -> write(admission.requests, admission.tokens, headers)
            is Admission.Refused -> write(admission.requests, admission.tokens, headers)
            Admission.Unlimited, Admission.Unchecked -> return
        }
    }

    private fun write(
        requests: LimitState?,
        tokens: LimitState?,
        headers: HttpHeaders,
    ) {
        requests?.let {
            headers.set(GatewayHeaders.LIMIT_REQUESTS, it.limit.toString())
            headers.set(GatewayHeaders.REMAINING_REQUESTS, it.remaining.toString())
            headers.set(GatewayHeaders.RESET_REQUESTS, reset(it.resetsIn))
        }
        tokens?.let {
            headers.set(GatewayHeaders.LIMIT_TOKENS, it.limit.toString())
            headers.set(GatewayHeaders.REMAINING_TOKENS, it.remaining.toString())
            headers.set(GatewayHeaders.RESET_TOKENS, reset(it.resetsIn))
        }
    }

    /** `17ms`, `6s`, `1m0s`, rounded up. */
    private fun reset(duration: Duration): String {
        val millis = duration.inWholeNanoseconds.ceilDiv(NANOS_PER_MILLI)
        if (millis < MILLIS_PER_SECOND) return "${millis}ms"
        val seconds = millis.ceilDiv(MILLIS_PER_SECOND)
        val minutes = seconds / SECONDS_PER_MINUTE
        return if (minutes == 0L) "${seconds}s" else "${minutes}m${seconds % SECONDS_PER_MINUTE}s"
    }

    private fun Long.ceilDiv(divisor: Long): Long = Math.ceilDiv(this, divisor)
}
