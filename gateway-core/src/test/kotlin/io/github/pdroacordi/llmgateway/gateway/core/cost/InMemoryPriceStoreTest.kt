package io.github.pdroacordi.llmgateway.gateway.core.cost

import io.github.pdroacordi.llmgateway.gateway.core.error.PriceStoreUnavailable
import io.github.pdroacordi.llmgateway.gateway.core.team.PageRequest
import io.github.pdroacordi.llmgateway.gateway.core.team.StoreResult
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class InMemoryPriceStoreTest : PriceStoreContract() {
    override fun store(): PriceStorePort = InMemoryPriceStore()

    @Test
    fun `an outage fails every operation and stores nothing`() =
        runTest {
            val store = InMemoryPriceStore().also { it.available = false }
            val unavailable = StoreResult.Failed(PriceStoreUnavailable)

            assertEquals(unavailable, store.add(TestPrices.price(1)))
            assertEquals(unavailable, store.list(PageRequest()))
            assertEquals(unavailable, store.loadAll())
            store.available = true
            assertEquals(StoreResult.Ok(emptyList<ModelPrice>()), store.loadAll())
        }
}
