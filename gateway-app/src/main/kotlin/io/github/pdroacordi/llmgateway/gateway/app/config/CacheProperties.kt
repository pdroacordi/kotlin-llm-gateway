package io.github.pdroacordi.llmgateway.gateway.app.config

import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.util.unit.DataSize
import java.time.Duration

/** `llmgw.cache.*` (CACHE-01 section 5). Whether a team has a cache, and for how long, is the team's own setting. */
@ConfigurationProperties("llmgw.cache")
data class CacheProperties(
    /** What a Redis that hangs can add to a call. */
    val lookupTimeout: Duration,
    /** A larger reply is not stored. */
    val maxEntrySize: DataSize,
) {
    fun validate() {
        check(lookupTimeout in MIN_TIMEOUT..MAX_TIMEOUT) { "$PREFIX.lookup-timeout must be 1ms to 1s." }
        check(maxEntrySize in MIN_ENTRY..MAX_ENTRY) { "$PREFIX.max-entry-size must be 1KB to 1MB." }
    }

    private companion object {
        const val PREFIX = "llmgw.cache"
        val MIN_TIMEOUT: Duration = Duration.ofMillis(1)
        val MAX_TIMEOUT: Duration = Duration.ofSeconds(1)
        val MIN_ENTRY: DataSize = DataSize.ofKilobytes(1)
        val MAX_ENTRY: DataSize = DataSize.ofMegabytes(1)
    }
}
