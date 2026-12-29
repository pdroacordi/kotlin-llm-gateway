package io.github.pdroacordi.llmgateway.gateway.app.config

import org.springframework.boot.context.properties.ConfigurationProperties
import java.time.Duration

/** `llmgw.team-settings.*` (RL-01 section 5). */
@ConfigurationProperties("llmgw.team-settings")
data class TeamSettingsProperties(
    /** How long a changed setting can take to reach another replica. */
    val refreshInterval: Duration,
    /** The first load, attempts included. */
    val startupTimeout: Duration,
) {
    fun validate() {
        bounded("refresh-interval", refreshInterval, MAX_REFRESH_INTERVAL, "5m")
        bounded("startup-timeout", startupTimeout, MAX_STARTUP_TIMEOUT, "2m")
    }

    private fun bounded(
        name: String,
        value: Duration,
        maximum: Duration,
        maximumText: String,
    ) {
        check(value.isPositive && value <= maximum) { "$PREFIX.$name must be positive and at most $maximumText." }
    }

    private companion object {
        const val PREFIX = "llmgw.team-settings"
        val MAX_REFRESH_INTERVAL: Duration = Duration.ofMinutes(5)
        val MAX_STARTUP_TIMEOUT: Duration = Duration.ofMinutes(2)
    }
}
