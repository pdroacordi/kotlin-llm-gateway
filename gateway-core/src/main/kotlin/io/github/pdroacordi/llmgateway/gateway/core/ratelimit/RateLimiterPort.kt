package io.github.pdroacordi.llmgateway.gateway.core.ratelimit

import io.github.pdroacordi.llmgateway.gateway.core.chat.TokenCount
import io.github.pdroacordi.llmgateway.gateway.core.team.TeamId

/** One atomic step per call. Never throws for an outage, and never repeats a step that may have been applied. */
interface RateLimiterPort {
    /** Takes one request if a request and a token are left. */
    suspend fun admit(
        team: TeamId,
        limits: TeamLimits,
    ): Admission

    /** Adds [tokens], past the limit too. False: not known to be applied. */
    suspend fun charge(
        team: TeamId,
        limits: TeamLimits,
        tokens: TokenCount,
    ): Boolean
}
