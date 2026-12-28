package io.github.pdroacordi.llmgateway.gateway.core.cost

import io.github.pdroacordi.llmgateway.gateway.core.error.UsageLedgerUnavailable
import io.github.pdroacordi.llmgateway.gateway.core.team.StoreResult
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class InMemoryUsageLedgerTest : UsageLedgerContract() {
    private val fake = InMemoryUsageLedger()

    override fun ledger(): UsageLedgerPort = fake

    override fun rows(): List<LedgerRow> = fake.rows()

    @Test
    fun `an outage fails the append and keeps nothing of it`() =
        runTest {
            fake.available = false

            assertEquals(StoreResult.Failed(UsageLedgerUnavailable), fake.append(listOf(TestEvents.priced(1))))
            assertTrue(fake.rows().isEmpty())
        }
}
