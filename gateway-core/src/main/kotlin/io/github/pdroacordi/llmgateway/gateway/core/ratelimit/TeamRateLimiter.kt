package io.github.pdroacordi.llmgateway.gateway.core.ratelimit

import io.github.pdroacordi.llmgateway.gateway.core.chat.TokenCount
import io.github.pdroacordi.llmgateway.gateway.core.team.TeamId
import io.github.pdroacordi.llmgateway.gateway.core.team.TeamSettingsBook

/** Limits by team, from the snapshot, with [defaults] filled in. */
class TeamRateLimiter(
    private val book: TeamSettingsBook,
    private val port: RateLimiterPort,
    private val defaults: TeamLimits = TeamLimits.NONE,
) {
    suspend fun admit(team: TeamId): Admission {
        val limits = limits(team)
        return if (limits == TeamLimits.NONE) Admission.Unlimited else port.admit(team, limits)
    }

    /** False: [admit] would ask nothing. */
    fun isLimited(team: TeamId): Boolean = limits(team) != TeamLimits.NONE

    fun hasTokenLimit(team: TeamId): Boolean = limits(team).tokens != null

    /** True when there is nothing to charge. */
    suspend fun charge(
        team: TeamId,
        tokens: TokenCount,
    ): Boolean {
        val limits = limits(team)
        return limits.tokens == null || port.charge(team, limits, tokens)
    }

    private fun limits(team: TeamId): TeamLimits = book.limits(team).orDefaults(defaults)
}
