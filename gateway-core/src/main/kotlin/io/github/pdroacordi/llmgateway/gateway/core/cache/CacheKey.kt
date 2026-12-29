package io.github.pdroacordi.llmgateway.gateway.core.cache

import io.github.pdroacordi.llmgateway.gateway.core.team.TeamId

/** The range is also in V5__team_response_cache.sql. */
@JvmInline
value class CacheTtl(
    val seconds: Int,
) : Comparable<CacheTtl> {
    init {
        require(seconds in 1..MAX_SECONDS) { "A cache lifetime must be 1 to $MAX_SECONDS seconds" }
    }

    override fun compareTo(other: CacheTtl): Int = seconds.compareTo(other.seconds)

    companion object {
        const val MAX_SECONDS = 86_400

        fun ofOrNull(seconds: Long): CacheTtl? =
            if (seconds in 1L..MAX_SECONDS.toLong()) CacheTtl(seconds.toInt()) else null
    }
}

/** [digest] is an HMAC in lowercase hex, which already covers [team]. */
data class CacheKey(
    val team: TeamId,
    val digest: String,
) {
    override fun toString(): String = "CacheKey(team=$team)"
}
