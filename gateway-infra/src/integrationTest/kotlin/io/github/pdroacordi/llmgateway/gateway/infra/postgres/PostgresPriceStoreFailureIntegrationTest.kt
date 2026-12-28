package io.github.pdroacordi.llmgateway.gateway.infra.postgres

import io.github.pdroacordi.llmgateway.gateway.core.cost.ModelPrice
import io.github.pdroacordi.llmgateway.gateway.core.cost.PriceStorePort
import io.github.pdroacordi.llmgateway.gateway.core.cost.TestPrices
import io.github.pdroacordi.llmgateway.gateway.core.error.PriceStoreUnavailable
import io.github.pdroacordi.llmgateway.gateway.core.team.PageRequest
import io.github.pdroacordi.llmgateway.gateway.core.team.StoreResult
import io.github.pdroacordi.llmgateway.testsupport.PostgresDatabase
import io.github.pdroacordi.llmgateway.testsupport.SharedPostgres
import io.github.pdroacordi.llmgateway.testsupport.StackImages
import kotlinx.coroutines.runBlocking
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.assertThrows
import org.springframework.dao.DataAccessException
import org.testcontainers.DockerClientFactory
import org.testcontainers.postgresql.PostgreSQLContainer
import java.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime

/** A private container, because a pause would hit every other suite on a shared one. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PostgresPriceStoreFailureIntegrationTest {
    private val container = PostgreSQLContainer(StackImages.POSTGRES)
    private lateinit var database: PostgresDatabase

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
    }

    @AfterAll
    fun stop() {
        container.stop()
    }

    @Test
    fun `a paused server gives Unavailable on every operation within the deadline, and a recovery after it`() =
        runBlocking {
            val pool = TestPostgres.pool(database)
            val store = PostgresPriceStore(pool, 1.seconds)
            assertEquals(StoreResult.Ok(emptyList<ModelPrice>()), store.loadAll())
            val docker = DockerClientFactory.instance().client()
            docker.pauseContainerCmd(container.containerId).exec()
            try {
                val operations: List<suspend (PriceStorePort) -> StoreResult<*>> =
                    listOf({ it.loadAll() }, { it.list(PageRequest()) }, { it.add(TestPrices.price(1)) })
                operations.forEach { operation ->
                    var result: StoreResult<*>? = null
                    val took = measureTime { result = operation(store) }

                    assertEquals(StoreResult.Failed(PriceStoreUnavailable), result)
                    assertTrue(took < 1500.milliseconds) { "took $took" }
                }
            } finally {
                docker.unpauseContainerCmd(container.containerId).exec()
            }
            await()
                .atMost(Duration.ofSeconds(10))
                .pollInterval(Duration.ofMillis(100))
                .until { runBlocking { store.loadAll() } is StoreResult.Ok }
            pool.dispose()
        }

    @Test
    fun `a deadlock on an insert gives Unavailable, stores nothing, and the retry works`() =
        runBlocking {
            val deadlocked = SharedPostgres.database("price_deadlock").also { TestPostgres.migrate(it) }
            val pool = TestPostgres.pool(deadlocked)
            val store = PostgresPriceStore(pool, 5.seconds)

            val refused =
                TestPostgres.raising(deadlocked, "model_prices", "40P01") { store.add(TestPrices.price(1)) }

            assertEquals(StoreResult.Failed(PriceStoreUnavailable), refused)
            assertEquals(StoreResult.Ok(emptyList<ModelPrice>()), store.loadAll())
            assertTrue(store.add(TestPrices.price(1)) is StoreResult.Ok)
            pool.dispose()
        }

    @Test
    fun `a bad statement is an exception, not Unavailable`() =
        runBlocking {
            val pool = TestPostgres.pool(SharedPostgres.database("no_price_table"))

            assertThrows<DataAccessException> { PostgresPriceStore(pool, 5.seconds).loadAll() }
            pool.dispose()
        }

    @Test
    fun `a row that cannot be mapped is an exception, not Unavailable`() =
        runBlocking {
            val broken = SharedPostgres.database("broken_price").also { TestPostgres.migrate(it) }
            TestPostgres.execute(
                broken,
                """
                INSERT INTO model_prices VALUES ('01900000-0000-7000-8000-00000000000a', 'openai', 'mock-chat',
                    'Not A Tier', 0, now(), 1, 1, NULL, NULL, NULL, now())
                """.trimIndent(),
            )
            val pool = TestPostgres.pool(broken)

            assertThrows<IllegalStateException> { PostgresPriceStore(pool, 5.seconds).loadAll() }
            pool.dispose()
        }
}
