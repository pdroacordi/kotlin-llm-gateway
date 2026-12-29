package io.github.pdroacordi.llmgateway.gateway.app.config

import io.github.pdroacordi.llmgateway.gateway.core.ratelimit.RequestsPerMinute
import io.github.pdroacordi.llmgateway.gateway.core.ratelimit.TeamLimits
import io.github.pdroacordi.llmgateway.gateway.core.ratelimit.TokensPerMinute
import org.springframework.boot.context.properties.ConfigurationProperties
import java.time.Duration

/** `llmgw.rate-limit.*` (RL-01 section 5). */
@ConfigurationProperties("llmgw.rate-limit")
data class RateLimitProperties(
    /** One decision or charge. */
    val timeout: Duration,
    /** For a team with no limit of its own. Null: no limit. */
    val defaultRequestsPerMinute: Int?,
    val defaultTokensPerMinute: Long?,
) {
    fun validate() {
        check(timeout in MIN_TIMEOUT..MAX_TIMEOUT) { "$PREFIX.timeout must be 1ms to 1s." }
        check(defaultRequestsPerMinute == null || defaultRequestsPerMinute in 1..RequestsPerMinute.MAX) {
            "$PREFIX.default-requests-per-minute must be 1 to ${RequestsPerMinute.MAX}."
        }
        check(defaultTokensPerMinute == null || defaultTokensPerMinute in 1..TokensPerMinute.MAX) {
            "$PREFIX.default-tokens-per-minute must be 1 to ${TokensPerMinute.MAX}."
        }
    }

    /** After [validate]. */
    fun defaults(): TeamLimits =
        TeamLimits(defaultRequestsPerMinute?.let(::RequestsPerMinute), defaultTokensPerMinute?.let(::TokensPerMinute))

    private companion object {
        const val PREFIX = "llmgw.rate-limit"
        val MIN_TIMEOUT: Duration = Duration.ofMillis(1)
        val MAX_TIMEOUT: Duration = Duration.ofSeconds(1)
    }
}
