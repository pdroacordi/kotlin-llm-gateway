package io.github.pdroacordi.llmgateway.gateway.core.ratelimit

import kotlin.time.Duration

enum class LimitKind { REQUESTS, TOKENS }

/** [remaining] is never negative. [resetsIn]: until nothing is in use. */
data class LimitState(
    val limit: Long,
    val remaining: Long,
    val resetsIn: Duration,
)

sealed interface Admission {
    /** The team has no limit; nothing was asked. */
    data object Unlimited : Admission

    data class Admitted(
        val requests: LimitState?,
        val tokens: LimitState?,
    ) : Admission

    /** [by] is the kind with the longer wait. */
    data class Refused(
        val by: LimitKind,
        val retryAfter: Duration,
        val requests: LimitState?,
        val tokens: LimitState?,
    ) : Admission

    /** The limiter did not answer: the call goes on (ADR-026). */
    data object Unchecked : Admission
}
