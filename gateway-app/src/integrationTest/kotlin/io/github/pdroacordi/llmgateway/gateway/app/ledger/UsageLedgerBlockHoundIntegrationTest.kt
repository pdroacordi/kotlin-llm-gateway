package io.github.pdroacordi.llmgateway.gateway.app.ledger

import io.github.pdroacordi.llmgateway.gateway.app.auth.PostgresBackedTest
import io.github.pdroacordi.llmgateway.gateway.core.cost.TestEvents
import io.github.pdroacordi.llmgateway.gateway.core.cost.UsageLedgerPort
import io.github.pdroacordi.llmgateway.gateway.infra.ledger.BufferedUsageSink
import io.github.pdroacordi.llmgateway.gateway.infra.ledger.BufferedUsageSinkConfig
import io.github.pdroacordi.llmgateway.testsupport.SharedPostgres
import kotlinx.coroutines.reactor.asCoroutineDispatcher
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import reactor.core.scheduler.Schedulers
import kotlin.time.Duration.Companion.seconds

/**
 * In the app the writer runs on `Dispatchers.Default`, which BlockHound does not watch
 * (docs/knowledge/gotchas/blockhound-does-not-watch-dispatchers-default.md), so this one runs where it does.
 */
class UsageLedgerBlockHoundIntegrationTest(
    @Autowired private val ledger: UsageLedgerPort,
) : PostgresBackedTest() {
    // A report would be an Error in the writer, which ends it: the rows after it would then be missing.
    @Test
    fun `the real appends never block the writer's thread`() {
        val writer = Schedulers.newParallel("usage-writer", 1)
        try {
            val sink =
                BufferedUsageSink(ledger, BufferedUsageSinkConfig(EVENTS, 30.seconds), writer.asCoroutineDispatcher())

            repeat(EVENTS) { sink.record(TestEvents.priced(it + 1L)) }
            sink.close()

            assertEquals(EVENTS.toLong(), sink.stats().written) { sink.stats().toString() }
            assertEquals(EVENTS, LedgerRows.all(DATABASE).size)
        } finally {
            writer.dispose()
        }
    }

    private companion object {
        const val EVENTS = 10_000
        val DATABASE = SharedPostgres.database("usage_ledger_block_hound")

        @JvmStatic
        @DynamicPropertySource
        fun database(registry: DynamicPropertyRegistry) {
            register(registry, DATABASE)
        }
    }
}
