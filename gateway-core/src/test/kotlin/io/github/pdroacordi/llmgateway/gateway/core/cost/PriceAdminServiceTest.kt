package io.github.pdroacordi.llmgateway.gateway.core.cost

import io.github.pdroacordi.llmgateway.gateway.core.chat.ServiceTier
import io.github.pdroacordi.llmgateway.gateway.core.chat.TokenCount
import io.github.pdroacordi.llmgateway.gateway.core.cost.TestPrices.KEY
import io.github.pdroacordi.llmgateway.gateway.core.cost.TestPrices.NOW
import io.github.pdroacordi.llmgateway.gateway.core.cost.TestPrices.RATES
import io.github.pdroacordi.llmgateway.gateway.core.error.GatewayError
import io.github.pdroacordi.llmgateway.gateway.core.error.PriceStoreUnavailable
import io.github.pdroacordi.llmgateway.gateway.core.request.UuidV7Generator
import io.github.pdroacordi.llmgateway.gateway.core.team.PageRequest
import io.github.pdroacordi.llmgateway.gateway.core.team.StoreResult
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.random.Random

class PriceAdminServiceTest {
    private class MovingClock(
        var now: Instant,
    ) : Clock() {
        override fun instant(): Instant = now

        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId): Clock = this
    }

    private val clock = MovingClock(NOW)
    private val store = InMemoryPriceStore()
    private val book = PriceBook(store)
    private val service = service(store, book)

    private fun service(
        store: PriceStorePort,
        book: PriceBook,
    ): PriceAdminService = PriceAdminService(store, book, UuidV7Generator(clock, Random(1)), clock)

    private fun <T> StoreResult<T>.ok(): T = (this as StoreResult.Ok).value

    private fun new(
        from: Instant? = null,
        above: Long = 0,
        key: PriceKey = KEY,
    ): NewPrice = NewPrice(key, TokenCount(above), from, RATES)

    private suspend fun listed(): List<Boolean?> =
        service
            .list(PageRequest())
            .ok()
            .items
            .map { it.inEffect }

    @Test
    fun `a price gets a UUIDv7, the clock's time, and its start defaults to now`() =
        runTest {
            val price = service.add(new()).ok().price

            assertEquals(NOW, price.createdAt)
            assertEquals(NOW, price.effectiveFrom)
            assertEquals('7', price.id.toString()[VERSION_INDEX])
            assertEquals(KEY, price.key)
            assertEquals(RATES, price.rates)
        }

    @Test
    fun `a start one microsecond before now is refused with param effective_from, and nothing is stored`() =
        runTest {
            val failure = service.add(new(from = NOW.minusNanos(1_000))) as StoreResult.Failed

            assertEquals("effective_from", (failure.error as GatewayError.InvalidRequest).param)
            assertTrue(store.loadAll().ok().isEmpty())
        }

    @Test
    fun `a start equal to now is accepted`() =
        runTest {
            assertEquals(
                NOW,
                service
                    .add(new(from = NOW))
                    .ok()
                    .price.effectiveFrom,
            )
        }

    @Test
    fun `the snapshot holds the row when add returns`() =
        runTest {
            val added = service.add(new()).ok()

            assertEquals(added.price, book.catalog?.inEffect(KEY, TokenCount(1), NOW))
            assertEquals(true, added.inEffect)
        }

    @Test
    fun `a failed refresh still returns the stored row, with in_effect unknown`() =
        runTest {
            val noLoads =
                object : PriceStorePort by store {
                    override suspend fun loadAll(): StoreResult<List<ModelPrice>> =
                        StoreResult.Failed(PriceStoreUnavailable)
                }

            val added = service(noLoads, PriceBook(noLoads)).add(new()).ok()

            assertEquals(listOf(added.price), store.loadAll().ok())
            assertNull(added.inEffect)
        }

    private fun loading(load: suspend () -> StoreResult<List<ModelPrice>>): PriceAdminService {
        val scripted =
            object : PriceStorePort by store {
                override suspend fun loadAll(): StoreResult<List<ModelPrice>> = load()
            }
        return service(scripted, PriceBook(scripted))
    }

    @Test
    fun `a refresh that throws still returns the stored row, or a retry would add another`() =
        runTest {
            val added = loading { error("a row that cannot be mapped") }.add(new()).ok()

            assertEquals(listOf(added.price), store.loadAll().ok())
        }

    @Test
    fun `a call cancelled in the refresh does not go on`() =
        runTest {
            var returned = false
            val call =
                launch {
                    loading { awaitCancellation() }.add(new())
                    returned = true
                }
            testScheduler.runCurrent()
            assertEquals(1, store.loadAll().ok().size)

            call.cancelAndJoin()

            assertFalse(returned)
        }

    @Test
    fun `an outage is the store's failure on both operations`() =
        runTest {
            store.available = false

            assertEquals(StoreResult.Failed(PriceStoreUnavailable), service.add(new()))
            assertEquals(StoreResult.Failed(PriceStoreUnavailable), service.list(PageRequest()))
        }

    @Test
    fun `a later row takes the earlier one out of effect, and the list keeps both`() =
        runTest {
            service.add(new())
            clock.now = NOW.plusSeconds(1)
            service.add(new())

            assertEquals(listOf(false, true), listed())
        }

    @Test
    fun `a scheduled price comes into effect with no write and no refresh`() =
        runTest {
            service.add(new())
            clock.now = NOW.plusMillis(1)
            assertEquals(false, service.add(new(from = NOW.plusSeconds(3))).ok().inEffect)
            assertEquals(listOf(true, false), listed())

            clock.now = NOW.plusSeconds(3)

            assertEquals(listOf(false, true), listed())
        }

    @Test
    fun `each band and each tier is in effect on its own`() =
        runTest {
            service.add(new())
            clock.now = NOW.plusMillis(1)
            service.add(new(above = 100_000))
            clock.now = NOW.plusMillis(2)
            service.add(new(key = KEY.copy(tier = ServiceTier.reported("priority"))))

            assertEquals(listOf(true, true, true), listed())
        }

    @Test
    fun `in_effect is unknown before a catalog is loaded`() =
        runTest {
            store.add(TestPrices.price(1))

            assertEquals(listOf<Boolean?>(null), listed())
        }

    @Test
    fun `a page keeps the store's has_more`() =
        runTest {
            service.add(new())
            clock.now = NOW.plusMillis(1)
            service.add(new())

            assertTrue(service.list(PageRequest(1)).ok().hasMore)
        }

    private companion object {
        // The version digit in the canonical 8-4-4-4-12 text.
        const val VERSION_INDEX = 14
    }
}
