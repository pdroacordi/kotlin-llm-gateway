package io.github.pdroacordi.llmgateway.gateway.core.ratelimit

// The ranges are also in V4__team_rate_limits.sql.

@JvmInline
value class RequestsPerMinute(
    val value: Int,
) {
    init {
        require(value in 1..MAX) { "Requests per minute must be 1 to $MAX" }
    }

    companion object {
        const val MAX = 1_000_000
    }
}

@JvmInline
value class TokensPerMinute(
    val value: Long,
) {
    init {
        require(value in 1..MAX) { "Tokens per minute must be 1 to $MAX" }
    }

    companion object {
        const val MAX = 1_000_000_000L
    }
}

/** Null: no limit of that kind. */
data class TeamLimits(
    val requests: RequestsPerMinute?,
    val tokens: TokensPerMinute?,
) {
    fun orDefaults(defaults: TeamLimits): TeamLimits =
        TeamLimits(requests ?: defaults.requests, tokens ?: defaults.tokens)

    companion object {
        val NONE = TeamLimits(null, null)
    }
}
