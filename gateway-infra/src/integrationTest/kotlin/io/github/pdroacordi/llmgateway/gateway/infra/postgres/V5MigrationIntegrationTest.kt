package io.github.pdroacordi.llmgateway.gateway.infra.postgres

import io.github.pdroacordi.llmgateway.gateway.core.cache.CacheTtl
import io.github.pdroacordi.llmgateway.testsupport.SharedPostgres
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Assertions.assertDoesNotThrow
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.sql.SQLException
import kotlin.uuid.Uuid

class V5MigrationIntegrationTest {
    // The next migration extends this set.
    @Test
    fun `the applied versions are 1 to 5`() {
        assertEquals(setOf("1", "2", "3", "4", "5"), strings("SELECT version FROM flyway_schema_history").toSet())
    }

    @Test
    fun `a team from before has the cache off`() {
        val stored = "SELECT coalesce(response_cache_ttl_seconds::text, 'null') FROM teams WHERE name = 'before'"

        assertEquals(listOf("null"), strings(stored))
    }

    @ParameterizedTest
    @ValueSource(ints = [0, -1, 86_401])
    fun `a lifetime out of range is refused`(seconds: Int) {
        val failure = assertThrows<SQLException> { insert(seconds) }

        assertEquals("23514", failure.sqlState)
        assertTrue("teams_response_cache_ttl_range" in failure.message.orEmpty()) { failure.message.orEmpty() }
    }

    @ParameterizedTest
    @ValueSource(ints = [1, CacheTtl.MAX_SECONDS])
    fun `the ends of the range are accepted`(seconds: Int) {
        assertDoesNotThrow { insert(seconds) }
    }

    private fun insert(seconds: Int) {
        val id = Uuid.random()
        TestPostgres.execute(
            DATABASE,
            "INSERT INTO teams (id, name, created_at, response_cache_ttl_seconds) " +
                "VALUES ('$id', 'team-$id', now(), $seconds)",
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
            SharedPostgres.database("v5_migration").also {
                Flyway
                    .configure()
                    .dataSource(it.jdbcUrl, it.username, it.password)
                    .locations("classpath:db/migration/gateway")
                    .target("4")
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
