package io.github.pdroacordi.llmgateway.gateway.infra.postgres

import io.github.pdroacordi.llmgateway.gateway.core.cost.LedgerRow
import io.github.pdroacordi.llmgateway.testsupport.PostgresDatabase
import java.sql.ResultSet

/** The ledger as SQL reads it, over JDBC: the port cannot read. */
internal object TestLedger {
    fun rows(database: PostgresDatabase): List<LedgerRow> =
        TestPostgres.jdbc(database) { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery("SELECT * FROM usage_ledger").use { rows ->
                    buildList {
                        while (rows.next()) add(rows.ledgerRow())
                    }
                }
            }
        }

    private fun ResultSet.longOrNull(column: String): Long? = getLong(column).takeUnless { wasNull() }

    private fun ResultSet.ledgerRow(): LedgerRow =
        LedgerRow(
            requestId = getString("request_id"),
            callIndex = getInt("call_index"),
            teamId = getString("team_id"),
            operation = getString("operation"),
            outcome = getString("outcome"),
            deployment = getString("deployment"),
            provider = getString("provider"),
            model = getString("model"),
            responseModel = getString("response_model"),
            serviceTier = getString("service_tier"),
            usageEstimated = getBoolean("usage_estimated").takeUnless { wasNull() },
            inputTokens = longOrNull("input_tokens"),
            outputTokens = longOrNull("output_tokens"),
            cachedInputTokens = longOrNull("cached_input_tokens"),
            cacheWriteTokens = longOrNull("cache_write_tokens"),
            cacheWriteLongTokens = longOrNull("cache_write_long_tokens"),
            audioTokens = longOrNull("audio_tokens"),
            cost = longOrNull("cost"),
            priceId = getString("price_id"),
            unpricedReason = getString("unpriced_reason"),
            requestedAt = getTimestamp("requested_at").toInstant(),
            endedAt = getTimestamp("ended_at").toInstant(),
        )
}
