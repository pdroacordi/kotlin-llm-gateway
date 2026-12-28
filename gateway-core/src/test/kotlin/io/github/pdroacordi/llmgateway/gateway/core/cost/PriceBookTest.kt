package io.github.pdroacordi.llmgateway.gateway.core.cost

import io.github.pdroacordi.llmgateway.gateway.core.chat.TokenCount
import io.github.pdroacordi.llmgateway.gateway.core.cost.TestPrices.KEY
import io.github.pdroacordi.llmgateway.gateway.core.cost.TestPrices.NOW
import io.github.pdroacordi.llmgateway.gateway.core.cost.TestPrices.price
import io.github.pdroacordi.llmgateway.gateway.core.team.StoreResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PriceBookTest {
    private val store = InMemoryPriceStore()
    private val book = PriceBook(store)

    private fun PriceBook.current(): ModelPrice? = catalog?.inEffect(KEY, TokenCount(1), NOW)

    @Test
    fun `there is no catalog before a load, and an empty one after loading no rows`() =
        runTest {
            assertNull(book.catalog)

            assertTrue(book.refresh())

            assertTrue(book.catalog != null)
            assertNull(book.current())
        }

    @Test
    fun `a refresh publishes the rows of the store`() =
        runTest {
            store.add(price(1))

            assertTrue(book.refresh())

            assertEquals(price(1), book.current())
        }

    @Test
    fun `an outage keeps the last catalog, and leaves none when none was loaded`() =
        runTest {
            store.available = false
            assertFalse(book.refresh())
            assertNull(book.catalog)
            store.available = true
            store.add(price(1))
            book.refresh()
            store.available = false

            assertFalse(book.refresh())

            assertEquals(price(1), book.current())
        }

    @Test
    fun `a slow load that began before an insert does not overwrite the load that followed it`() =
        runTest {
            val firstLoad = CompletableDeferred<Unit>()
            val slowAtFirst =
                object : PriceStorePort by store {
                    private var loads = 0

                    override suspend fun loadAll(): StoreResult<List<ModelPrice>> {
                        loads += 1
                        val rows = store.loadAll()
                        if (loads == 1) firstLoad.await()
                        return rows
                    }
                }
            val book = PriceBook(slowAtFirst)
            val periodic = launch { book.refresh() }
            runCurrent()
            store.add(price(1))
            val afterInsert = launch { book.refresh() }
            runCurrent()

            firstLoad.complete(Unit)
            periodic.join()
            afterInsert.join()

            assertEquals(price(1), book.current())
        }
}
