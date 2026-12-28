package io.github.pdroacordi.llmgateway.gateway.infra.postgres

import io.github.pdroacordi.llmgateway.testsupport.SharedPostgres
import org.junit.jupiter.api.Assertions.assertDoesNotThrow
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.sql.SQLException
import kotlin.uuid.Uuid

class V2MigrationIntegrationTest {
    /** The rates in column order: input, output, cache read, cache write, cache write long. */
    private fun insert(
        rates: String,
        above: Long = 0,
    ) {
        TestPostgres.execute(
            DATABASE,
            """
            INSERT INTO model_prices VALUES
                ('${Uuid.random()}', 'openai', 'mock-chat', 'standard', $above, now(), $rates, now())
            """.trimIndent(),
        )
    }

    // The next migration extends this set.
    @Test
    fun `the applied versions are 1 and 2`() {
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

        assertEquals(setOf("1", "2"), versions)
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "-1, 0, 0, 0, 0",
            "0, -1, 0, 0, 0",
            "0, 0, -1, NULL, 0",
            "0, 0, NULL, -1, 0",
            "0, 0, 0, 0, -1",
        ],
    )
    fun `a negative rate is refused, required or optional`(rates: String) {
        assertNotNegative { insert(rates) }
    }

    @Test
    fun `a negative threshold is refused`() {
        assertNotNegative { insert("0, 0, 0, 0, 0", above = -1) }
    }

    @Test
    fun `null optional rates are accepted`() {
        assertDoesNotThrow { insert("0, 0, NULL, NULL, NULL") }
    }

    private fun assertNotNegative(insert: () -> Unit) {
        val failure = assertThrows<SQLException> { insert() }

        assertEquals("23514", failure.sqlState)
        assertTrue("model_prices_not_negative" in failure.message.orEmpty()) { failure.message.orEmpty() }
    }

    private companion object {
        val DATABASE = SharedPostgres.database("v2_migration").also { TestPostgres.migrate(it) }
    }
}
