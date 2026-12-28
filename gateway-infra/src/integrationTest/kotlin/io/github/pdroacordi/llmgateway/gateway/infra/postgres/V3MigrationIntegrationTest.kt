package io.github.pdroacordi.llmgateway.gateway.infra.postgres

import io.github.pdroacordi.llmgateway.testsupport.SharedPostgres
import org.junit.jupiter.api.Assertions.assertDoesNotThrow
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import java.sql.SQLException
import kotlin.uuid.Uuid

class V3MigrationIntegrationTest {
    /** A priced row, with the columns of [changes] set to its SQL values instead. */
    private fun insert(changes: Map<String, String> = emptyMap()) {
        val row = PRICED + ("request_id" to "'${Uuid.random()}'") + changes
        TestPostgres.execute(
            DATABASE,
            "INSERT INTO usage_ledger (${row.keys.joinToString()}) VALUES (${row.values.joinToString()})",
        )
    }

    // The next migration extends this set.
    @Test
    fun `the applied versions are 1, 2 and 3`() {
        val versions =
            TestPostgres.jdbc(DATABASE) { connection ->
                connection.createStatement().use { statement ->
                    val sql = "SELECT version FROM flyway_schema_history WHERE version IS NOT NULL"
                    statement.executeQuery(sql).use { rows ->
                        buildSet {
                            while (rows.next()) add(rows.getString(1))
                        }
                    }
                }
            }

        assertEquals(setOf("1", "2", "3"), versions)
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "call_index", "input_tokens", "output_tokens", "cached_input_tokens", "cache_write_tokens",
            "cache_write_long_tokens", "audio_tokens", "cost",
        ],
    )
    fun `a negative number is refused, required or optional`(column: String) {
        assertRefused("usage_ledger_not_negative", mapOf(column to "-1"))
    }

    @Test
    fun `a row with both a cost and a reason, or neither, is refused`() {
        assertRefused("usage_ledger_cost_or_reason", mapOf("unpriced_reason" to "'no_price'"))
        assertRefused("usage_ledger_cost_or_reason", mapOf("cost" to "NULL"))
    }

    @ParameterizedTest
    @ValueSource(strings = ["input_tokens", "output_tokens"])
    fun `a cost with no tokens to back it is refused`(column: String) {
        assertRefused("usage_ledger_cost_needs_usage", mapOf(column to "NULL"))
    }

    @ParameterizedTest
    @CsvSource(
        "0, 0",
        "32767, 9223372036854775807",
    )
    fun `the ends of each range are accepted`(
        index: String,
        cost: String,
    ) {
        assertDoesNotThrow { insert(mapOf("call_index" to index, "cost" to cost)) }
    }

    @Test
    fun `null optional columns are accepted`() {
        val unknown =
            listOf(
                "response_model",
                "service_tier",
                "usage_estimated",
                "input_tokens",
                "output_tokens",
                "cached_input_tokens",
                "cache_write_tokens",
                "cache_write_long_tokens",
                "audio_tokens",
                "cost",
                "price_id",
            ).associateWith { "NULL" }

        assertDoesNotThrow { insert(unknown + ("unpriced_reason" to "'usage_unknown'")) }
    }

    private fun assertRefused(
        constraint: String,
        changes: Map<String, String>,
    ) {
        val failure = assertThrows<SQLException> { insert(changes) }

        assertEquals("23514", failure.sqlState)
        assertTrue(constraint in failure.message.orEmpty()) { failure.message.orEmpty() }
    }

    private companion object {
        val PRICED =
            mapOf(
                "call_index" to "0",
                "team_id" to "'01900000-0000-7000-8000-000000000001'",
                "operation" to "'chat'",
                "outcome" to "'answered'",
                "deployment" to "'openai'",
                "provider" to "'openai'",
                "model" to "'mock-chat'",
                "input_tokens" to "1",
                "output_tokens" to "1",
                "cost" to "1",
                "price_id" to "'01900000-0000-7000-8000-000000000002'",
                "requested_at" to "now()",
                "ended_at" to "now()",
            )
        val DATABASE = SharedPostgres.database("v3_migration").also { TestPostgres.migrate(it) }
    }
}
