package io.github.pdroacordi.llmgateway.gateway.app.config

import io.github.pdroacordi.llmgateway.gateway.app.isolatedGateway
import io.github.pdroacordi.llmgateway.gateway.core.cost.InMemoryPriceStore
import io.github.pdroacordi.llmgateway.gateway.core.cost.ModelPrice
import io.github.pdroacordi.llmgateway.gateway.core.cost.PriceBook
import io.github.pdroacordi.llmgateway.gateway.core.cost.PriceStorePort
import io.github.pdroacordi.llmgateway.gateway.core.error.PriceStoreUnavailable
import io.github.pdroacordi.llmgateway.gateway.core.team.StoreResult
import io.r2dbc.spi.Connection
import io.r2dbc.spi.ConnectionFactory
import io.r2dbc.spi.ConnectionFactoryMetadata
import io.r2dbc.spi.R2dbcNonTransientResourceException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.reactivestreams.Publisher
import org.springframework.beans.factory.DisposableBean
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.boot.web.server.context.WebServerInitializedEvent
import org.springframework.context.ApplicationListener
import reactor.core.publisher.Mono
import java.time.Clock
import java.util.concurrent.atomic.AtomicInteger
import java.util.function.Supplier
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
@ExtendWith(OutputCaptureExtension::class)
class PriceCatalogRefresherTest {
    /** Answers each load with [answer], counted. */
    private class ScriptedStore(
        private val delegate: InMemoryPriceStore = InMemoryPriceStore(),
    ) : PriceStorePort by delegate {
        var loads = 0
            private set
        var answer: suspend () -> StoreResult<List<ModelPrice>> = { StoreResult.Ok(emptyList()) }

        override suspend fun loadAll(): StoreResult<List<ModelPrice>> {
            loads += 1
            return answer()
        }
    }

    private val store = ScriptedStore()
    private val book = PriceBook(store)
    private val outage: suspend () -> StoreResult<List<ModelPrice>> = { StoreResult.Failed(PriceStoreUnavailable) }

    private fun TestScope.refresher(): PriceCatalogRefresher =
        PriceCatalogRefresher(book, 30.seconds, 10.seconds, StandardTestDispatcher(testScheduler))

    // Destroyed on a failed assertion too: runTest would follow a live loop through virtual time for ever.
    private suspend fun TestScope.withRefresher(block: suspend (PriceCatalogRefresher) -> Unit) {
        val refresher = refresher()
        try {
            block(refresher)
        } finally {
            refresher.destroy()
        }
    }

    private fun TestScope.pass(intervals: Int) {
        advanceTimeBy(30.seconds * intervals)
        runCurrent()
    }

    private fun CapturedOutput.count(level: String): Int =
        // A stack trace names the class too, but without the logger's column.
        all.lines().count { " $level " in it && "PriceCatalogRefresher  " in it }

    @Test
    fun `the catalog is loaded again at each interval, and never after destroy`() =
        runTest {
            withRefresher { refresher ->
                refresher.start()
                runCurrent()
                assertEquals(0, store.loads)

                pass(1)
                assertEquals(1, store.loads)
                pass(2)
                assertEquals(3, store.loads)
                refresher.destroy()
                pass(3)

                assertEquals(3, store.loads)
            }
        }

    @Test
    fun `an outage logs one WARN when it starts and one INFO when it ends`(output: CapturedOutput) =
        runTest {
            withRefresher { refresher ->
                refresher.start()
                store.answer = outage
                pass(3)
                assertEquals(1, output.count("WARN")) { output.all }
                assertEquals(0, output.count("INFO")) { output.all }

                store.answer = { StoreResult.Ok(emptyList()) }
                pass(2)
                assertEquals(1, output.count("INFO")) { output.all }

                store.answer = outage
                pass(2)

                assertEquals(2, output.count("WARN")) { output.all }
            }
        }

    @Test
    fun `an exception does not end the loop, and logs one ERROR`(output: CapturedOutput) =
        runTest {
            withRefresher { refresher ->
                refresher.start()
                store.answer = { error("a row that cannot be mapped") }
                pass(3)
                assertEquals(3, store.loads)
                assertEquals(1, output.count("ERROR")) { output.all }

                store.answer = { StoreResult.Ok(emptyList()) }
                pass(1)

                assertNotNull(book.catalog)
            }
        }

    @Test
    fun `an Error is logged once and goes on up`(output: CapturedOutput) =
        runTest {
            store.answer = { throw NoClassDefFoundError("a broken deployment") }

            val thrown =
                try {
                    refresher().loadFirst()
                    null
                } catch (expected: NoClassDefFoundError) {
                    expected
                }

            assertNotNull(thrown)
            assertEquals(1, store.loads)
            assertEquals(1, output.count("ERROR")) { output.all }
        }

    @Test
    fun `the first load is tried again until one succeeds, with no refresher log`(output: CapturedOutput) =
        runTest {
            store.answer = { if (store.loads < 4) outage() else StoreResult.Ok(emptyList()) }

            refresher().loadFirst()

            assertEquals(4, store.loads)
            assertNotNull(book.catalog)
            assertTrue(currentTime < 1.seconds.inWholeMilliseconds) { "took $currentTime ms" }
            assertEquals(0, output.count("WARN") + output.count("INFO")) { output.all }
        }

    @Test
    fun `a first load that never succeeds ends at the deadline with one WARN, outage included`(output: CapturedOutput) =
        runTest {
            store.answer = outage
            withRefresher { refresher ->
                refresher.loadFirst()

                assertEquals(10.seconds.inWholeMilliseconds, currentTime)
                assertNull(book.catalog)
                refresher.start()
                pass(2)
                assertEquals(1, output.count("WARN")) { output.all }
            }
        }

    @Test
    fun `a hung first load ends at the deadline`() =
        runTest {
            store.answer = { awaitCancellation() }

            refresher().loadFirst()

            assertEquals(10.seconds.inWholeMilliseconds, currentTime)
        }

    @Test
    fun `the catalog is loaded when the server begins taking requests`() {
        val seen = mutableListOf<Boolean>()
        val listener =
            ApplicationListener<WebServerInitializedEvent> { event ->
                seen += event.applicationContext.getBean(PriceBook::class.java).catalog != null
            }

        isolatedGateway().listeners(listener).run("--server.port=0").close()

        assertEquals(listOf(true), seen)
    }

    /** Refuses every connection, and watches itself for calls while Spring destroys it. */
    private class ClosingFactory :
        ConnectionFactory,
        DisposableBean {
        val creates = AtomicInteger()

        @Volatile
        var createsWhileClosing = -1
            private set

        override fun create(): Publisher<out Connection> {
            creates.incrementAndGet()
            return Mono.error(R2dbcNonTransientResourceException("refused"))
        }

        override fun getMetadata(): ConnectionFactoryMetadata = ConnectionFactoryMetadata { "PostgreSQL" }

        override fun destroy() {
            // A refresh cancelled in flight may still end; one that starts after this pause is a live loop.
            Thread.sleep(SETTLE_MILLIS)
            val before = creates.get()
            Thread.sleep(WATCH_MILLIS)
            createsWhileClosing = creates.get() - before
        }
    }

    @Test
    fun `the loop has ended before the connection pool closes`() {
        val factory = ClosingFactory()

        ApplicationContextRunner()
            .withUserConfiguration(PriceConfiguration::class.java)
            .withBean(Clock::class.java, Supplier { Clock.systemUTC() })
            .withBean(ConnectionFactory::class.java, Supplier { factory })
            .withPropertyValues(
                "llmgw.prices.store-timeout=1s",
                "llmgw.prices.refresh-interval=10ms",
                "llmgw.prices.startup-timeout=50ms",
            ).run { context ->
                assertNull(context.startupFailure)
                val atStart = factory.creates.get()
                Thread.sleep(WATCH_MILLIS)
                assertTrue(factory.creates.get() > atStart) { "the loop must be running" }
            }

        assertEquals(0, factory.createsWhileClosing)
    }

    private companion object {
        const val SETTLE_MILLIS = 50L
        const val WATCH_MILLIS = 200L
    }
}
