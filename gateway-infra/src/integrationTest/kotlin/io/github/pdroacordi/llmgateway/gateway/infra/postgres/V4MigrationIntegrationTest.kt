package io.github.pdroacordi.llmgateway.gateway.infra.postgres

import io.github.pdroacordi.llmgateway.testsupport.SharedPostgres
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Assertions.assertDoesNotThrow
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import java.sql.SQLException
import kotlin.uuid.Uuid

class V4MigrationIntegrationTest {
    // The next migration extends this set.
    @Test
    fun `the applied versions are 1 to 4`() {
        assertEquals(setOf("1", "2", "3", "4"), strings("SELECT version FROM flyway_schema_history").toSet())
    }

    @Test
    fun `a team from before has no limits`() {
        val stored = "SELECT concat_ws(',', requests_per_minute, tokens_per_minute) FROM teams WHERE name = 'before'"

        assertEquals(listOf(""), strings(stored))
    }

    @ParameterizedTest
    @CsvSource(
        "requests_per_minute, 0, teams_requests_per_minute_range",
        "requests_per_minute, 1000001, teams_requests_per_minute_range",
        "tokens_per_minute, 0, teams_tokens_per_minute_range",
        "tokens_per_minute, 1000000001, teams_tokens_per_minute_range",
    )
    fun `a limit out of range is refused`(
        column: String,
        value: String,
        constraint: String,
    ) {
        val failure = assertThrows<SQLException> { insert(column, value) }

        assertEquals("23514", failure.sqlState)
        assertTrue(constraint in failure.message.orEmpty()) { failure.message.orEmpty() }
    }

    @ParameterizedTest
    @CsvSource(
        "requests_per_minute, 1",
        "requests_per_minute, 1000000",
        "tokens_per_minute, 1",
        "tokens_per_minute, 1000000000",
    )
    fun `the ends of each range are accepted`(
        column: String,
        value: String,
    ) {
        assertDoesNotThrow { insert(column, value) }
    }

    private fun insert(
        column: String,
        value: String,
    ) {
        val id = Uuid.random()
        TestPostgres.execute(
            DATABASE,
            "INSERT INTO teams (id, name, created_at, $column) VALUES ('$id', 'team-$id', now(), $value)",
        )
    }

    private fun strings(sql: String): List<String> =
        TestPostgres.jdbc(DATABASE) { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery(sql).use { rows ->
                    buildList { while (rows.next()) add(rows.getString(1)) }
                }
            }
        }

    private companion object {
        val DATABASE =
            SharedPostgres.database("v4_migration").also {
                Flyway
                    .configure()
                    .dataSource(it.jdbcUrl, it.username, it.password)
                    .locations("classpath:db/migration/gateway")
                    .target("3")
                    .load()
                    .migrate()
                TestPostgres.execute(
                    it,
                    "INSERT INTO teams (id, name, created_at) VALUES (gen_random_uuid(), 'before', now())",
                )
                TestPostgres.migrate(it)
            }
    }
}
