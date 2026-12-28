package io.github.pdroacordi.llmgateway.gateway.infra.postgres

import io.github.pdroacordi.llmgateway.gateway.core.cost.TestEvents
import io.github.pdroacordi.llmgateway.gateway.core.error.UsageLedgerUnavailable
import io.github.pdroacordi.llmgateway.gateway.core.team.StoreResult
import io.github.pdroacordi.llmgateway.testsupport.PostgresDatabase
import io.github.pdroacordi.llmgateway.testsupport.SharedPostgres
import io.github.pdroacordi.llmgateway.testsupport.StackImages
import io.r2dbc.pool.ConnectionPool
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.dao.DataAccessException
import org.testcontainers.DockerClientFactory
import org.testcontainers.postgresql.PostgreSQLContainer
import java.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime

/** A private container, because a pause would hit every other suite on a shared one. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PostgresUsageLedgerFailureIntegrationTest {
    private val container = PostgreSQLContainer(StackImages.POSTGRES)
    private lateinit var database: PostgresDatabase
    private lateinit var pool: ConnectionPool

    @BeforeAll
    fun start() {
        container.start()
        database =
            PostgresDatabase(
                container.host,
                container.firstMappedPort,
                container.databaseName,
                container.username,
                container.password,
            )
        TestPostgres.migrate(database)
        pool = TestPostgres.pool(database)
    }

    @AfterAll
    fun stop() {
        pool.dispose()
        container.stop()
    }

    @Test
    fun `a paused server gives Unavailable within the deadline, and the retry after it stores the event once`() =
        runBlocking {
            val ledger = PostgresUsageLedger(pool, 1.seconds)
            val event = TestEvents.priced(1)
            assertEquals(StoreResult.Ok(1), ledger.append(listOf(TestEvents.priced(2))))
            val docker = DockerClientFactory.instance().client()
            docker.pauseContainerCmd(container.containerId).exec()
            try {
                var result: StoreResult<Int>? = null
                val took = measureTime { result = ledger.append(listOf(event)) }

                assertEquals(StoreResult.Failed(UsageLedgerUnavailable), result)
                assertTrue(took < 1500.milliseconds) { "took $took" }
            } finally {
                docker.unpauseContainerCmd(container.containerId).exec()
            }
            await()
                .atMost(Duration.ofSeconds(10))
                .pollInterval(Duration.ofMillis(100))
                .until { runBlocking { ledger.append(listOf(event)) } is StoreResult.Ok }
            assertEquals(
                1,
                TestLedger.rows(database).count {
                    it.requestId ==
                        event.call.id.request
                            .toString()
                },
            )
        }

    // An exception would make the writer drop the batch as refused, although the server is only restarting.
    @Test
    @Suppress("InjectDispatcher")
    fun `a connection the server ends during an append gives Unavailable, not an exception`() =
        runBlocking {
            val ledger = PostgresUsageLedger(pool, 5.seconds)
            val blocked =
                TestPostgres.jdbc(database) { lock ->
                    lock.autoCommit = false
                    lock.createStatement().use { it.execute("LOCK TABLE usage_ledger IN ACCESS EXCLUSIVE MODE") }
                    val append = async(Dispatchers.Default) { ledger.append(listOf(TestEvents.priced(3))) }
                    await().atMost(Duration.ofSeconds(5)).until { terminateWaiting() }
                    runBlocking { append.await() }
                }

            assertEquals(StoreResult.Failed(UsageLedgerUnavailable), blocked)
        }

    // A deadlock, a serialization failure and another rollback Postgres asks a client to try again.
    @ParameterizedTest
    @ValueSource(strings = ["40P01", "40001", "40000"])
    fun `a rollback worth a retry gives Unavailable, not an exception`(sqlState: String) =
        runBlocking {
            val result =
                TestPostgres.raising(database, "usage_ledger", sqlState) {
                    PostgresUsageLedger(pool, 5.seconds).append(listOf(TestEvents.priced(4)))
                }

            assertEquals(StoreResult.Failed(UsageLedgerUnavailable), result)
        }

    @ParameterizedTest
    @ValueSource(strings = ["23514", "42501", "22021"])
    fun `a row or a statement Postgres refuses is an exception, not Unavailable`(sqlState: String) =
        runBlocking<Unit> {
            assertThrows<DataAccessException> {
                TestPostgres.raising(database, "usage_ledger", sqlState) {
                    PostgresUsageLedger(pool, 5.seconds).append(listOf(TestEvents.priced(5)))
                }
            }
        }

    /** Ends the backend that waits for the lock, as a restart does; false until there is one. */
    private fun terminateWaiting(): Boolean =
        TestPostgres.jdbc(database) { connection ->
            connection.createStatement().use { statement ->
                val sql =
                    "SELECT pg_terminate_backend(pid) FROM pg_stat_activity " +
                        "WHERE wait_event_type = 'Lock' AND query LIKE 'INSERT INTO usage_ledger%'"
                statement.executeQuery(sql).use { it.next() }
            }
        }

    @Test
    fun `a bad statement is an exception, not Unavailable`() =
        runBlocking {
            val empty = TestPostgres.pool(SharedPostgres.database("no_usage_ledger"))

            assertThrows<DataAccessException> {
                PostgresUsageLedger(empty, 5.seconds).append(listOf(TestEvents.priced(1)))
            }
            empty.dispose()
        }
}
