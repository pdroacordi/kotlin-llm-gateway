package io.github.pdroacordi.llmgateway.gateway.app.config

import org.springframework.boot.context.properties.ConfigurationProperties
import java.time.Duration

/** `llmgw.usage-ledger.*` (COST-02 section 5). */
@ConfigurationProperties("llmgw.usage-ledger")
data class UsageLedgerProperties(
    /** One append of up to 500 rows, acquire and query together. */
    val storeTimeout: Duration,
    /** Events held in memory. */
    val bufferSize: Int,
    /** What the last writes may add to a shutdown. */
    val shutdownTimeout: Duration,
) {
    fun validate() {
        bounded("store-timeout", storeTimeout, MAX_STORE_TIMEOUT, "10s")
        check(bufferSize in MIN_BUFFER_SIZE..MAX_BUFFER_SIZE) {
            "$PREFIX.buffer-size must be $MIN_BUFFER_SIZE to $MAX_BUFFER_SIZE."
        }
        bounded("shutdown-timeout", shutdownTimeout, MAX_SHUTDOWN_TIMEOUT, "30s")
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
        const val PREFIX = "llmgw.usage-ledger"
        const val MIN_BUFFER_SIZE = 1_000
        const val MAX_BUFFER_SIZE = 1_000_000
        val MAX_STORE_TIMEOUT: Duration = Duration.ofSeconds(10)
        val MAX_SHUTDOWN_TIMEOUT: Duration = Duration.ofSeconds(30)
    }
}
