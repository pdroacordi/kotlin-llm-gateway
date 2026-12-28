package io.github.pdroacordi.llmgateway.gateway.infra.ledger

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.github.pdroacordi.llmgateway.gateway.core.cost.TestEvents
import io.github.pdroacordi.llmgateway.gateway.core.cost.UsageEvent
import io.github.pdroacordi.llmgateway.gateway.core.cost.UsageLedgerPort
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.testTimeSource
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.RepeatedTest
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** On virtual time: the writer runs on the test's scheduler, so nothing happens until the clock moves. */
@OptIn(ExperimentalCoroutinesApi::class)
class BufferedUsageSinkTest {
    private val ledger = ScriptedLedger()
    private val sinks = mutableListOf<BufferedUsageSink>()
    private val log = ListAppender<ILoggingEvent>()
    private val logger = LoggerFactory.getLogger(BufferedUsageSink::class.java) as Logger

    @BeforeEach
    fun listen() {
        log.start()
        logger.addAppender(log)
    }

    @AfterEach
    fun stopListening() {
        logger.detachAppender(log)
    }

    /** Stops every sink: `runTest` ends only when nothing is scheduled, and an outage is retried without end. */
    private fun sinkTest(body: suspend TestScope.() -> Unit) =
        runTest {
            try {
                body()
            } finally {
                sinks.forEach { it.stop() }
            }
        }

    private fun TestScope.sink(capacity: Int = 1000): BufferedUsageSink =
        BufferedUsageSink(
            ledger,
            BufferedUsageSinkConfig(capacity, SHUTDOWN),
            StandardTestDispatcher(testScheduler),
            testTimeSource,
        ).also {
            sinks += it
            runCurrent()
        }

    private fun BufferedUsageSink.recordAll(numbers: IntRange) {
        numbers.forEach { record(event(it)) }
    }

    private fun event(number: Int): UsageEvent = TestEvents.priced(number.toLong())

    private fun BufferedUsageSink.assertBalanced() {
        val stats = stats()
        assertEquals(stats.recorded, stats.run { written + duplicates + waiting + lost.values.sum() }) { "$stats" }
    }

    private fun BufferedUsageSink.lost(reason: LossReason): Long = stats().lost.getValue(reason)

    /** The `lost=` values of the lines add up to the counts, reason by reason. */
    private fun BufferedUsageSink.assertLossesLogged() {
        val logged =
            lines(Level.ERROR)
                .mapNotNull { LOSS_LINE.matchEntire(it)?.destructured }
                .groupBy({ (reason) -> reason }, { (_, lost) -> lost.toLong() })
                .mapValues { it.value.sum() }
        val counted = stats().lost.filterValues { it > 0 }.mapKeys { it.key.label }
        assertEquals(counted, logged)
    }

    private fun lines(level: Level): List<String> = log.list.filter { it.level == level }.map { it.formattedMessage }

    @Test
    fun `a lone event is written at once`() =
        sinkTest {
            val sink = sink()

            sink.record(event(1))
            runCurrent()

            assertEquals(listOf(listOf(event(1))), ledger.batches)
            assertEquals(0, currentTime)
            assertEquals(UsageSinkStats(1, 1, 0, 0, LossReason.entries.associateWith { 0L }), sink.stats())
        }

    @Test
    fun `events that arrive during an append go in the next batch, in order`() =
        sinkTest {
            ledger.latency = 50.milliseconds
            val sink = sink()
            sink.record(event(1))
            runCurrent()

            sink.recordAll(2..4)
            assertEquals(4, sink.stats().waiting)
            advanceTimeBy(101.milliseconds)

            assertEquals(listOf(listOf(event(1)), (2..4).map(::event)), ledger.batches)
            assertEquals(4, sink.stats().written)
            sink.assertBalanced()
        }

    @Test
    fun `no batch is over 500`() =
        sinkTest {
            val sink = sink(capacity = 2000)

            sink.recordAll(1..1100)
            runCurrent()

            assertEquals(listOf(500, 500, 100), ledger.batches.map { it.size })
            assertEquals((1..1100).map(::event), ledger.batches.flatten())
            sink.assertBalanced()
        }

    @Test
    fun `an outage loses nothing, keeps the order, and pauses 100 ms doubling to 5 s`() =
        sinkTest {
            val sink = sink()
            ledger.store.available = false
            sink.record(event(1))
            runCurrent()
            sink.recordAll(2..5)

            val starts = mutableListOf(currentTime)
            var seen = ledger.batches.size
            repeat(20_000) {
                advanceTimeBy(1.milliseconds)
                runCurrent()
                if (ledger.batches.size > seen) starts += currentTime
                seen = ledger.batches.size
            }
            assertEquals(
                listOf(100L, 200, 400, 800, 1600, 3200, 5000, 5000),
                starts.zipWithNext { a, b -> b - a }.take(8),
            )
            assertEquals(5, sink.stats().waiting)
            ledger.store.available = true
            advanceTimeBy(5.seconds)
            runCurrent()

            assertEquals(listOf(listOf(event(1)), (2..5).map(::event)), ledger.batches.takeLast(2))
            assertTrue(ledger.batches.dropLast(1).all { it == listOf(event(1)) })
            assertEquals(5, sink.stats().written)
            sink.assertBalanced()
        }

    @Test
    fun `the pause starts again at 100 ms after a recovery`() =
        sinkTest {
            val sink = sink()
            ledger.store.available = false
            sink.record(event(1))
            advanceTimeBy(2.seconds)
            ledger.store.available = true
            advanceTimeBy(5.seconds)
            ledger.store.available = false
            sink.record(event(2))
            runCurrent()
            val attempts = ledger.batches.size

            advanceTimeBy(100.milliseconds)
            runCurrent()

            assertEquals(attempts + 1, ledger.batches.size)
        }

    @Test
    fun `an append that commits and then times out is written once and counted as a duplicate`() =
        sinkTest {
            val sink = sink()
            ledger.losesAnswers = true
            sink.record(event(1))
            runCurrent()
            ledger.losesAnswers = false
            advanceTimeBy(101.milliseconds)

            assertEquals(1, ledger.store.rows().size)
            assertEquals(0, sink.stats().written)
            assertEquals(1, sink.stats().duplicates)
            sink.assertBalanced()
        }

    @Test
    fun `a full queue drops the new event, counts it, and keeps the old ones`() =
        sinkTest {
            val sink = sink(capacity = 3)
            ledger.store.available = false
            sink.record(event(1))
            runCurrent()

            sink.recordAll(2..6)

            assertEquals(2, sink.lost(LossReason.BUFFER_FULL))
            assertEquals(4, sink.stats().waiting)
            sink.assertBalanced()
            ledger.store.available = true
            advanceTimeBy(1.seconds)
            assertEquals(
                (1..4)
                    .map {
                        event(it)
                            .call.id.request
                            .toString()
                    }.toSet(),
                storedIds(),
            )
            sink.assertBalanced()
        }

    private fun storedIds(): Set<String> =
        ledger.store
            .rows()
            .map { it.requestId }
            .toSet()

    @Test
    fun `a bad event costs one row, not its batch, and the next batch is written`() =
        sinkTest {
            ledger.latency = 1.milliseconds
            ledger.bad = { it == event(3) }
            val sink = sink()
            sink.record(event(1))
            runCurrent()
            sink.recordAll(2..4)
            advanceTimeBy(100.milliseconds)
            sink.record(event(5))
            advanceTimeBy(100.milliseconds)

            assertEquals(
                listOf(1, 2, 4, 5)
                    .map {
                        event(it)
                            .call.id.request
                            .toString()
                    }.toSet(),
                storedIds(),
            )
            assertEquals(1, sink.lost(LossReason.REFUSED))
            assertEquals(4, sink.stats().written)
            sink.assertBalanced()
        }

    @Test
    fun `a refused event is one ERROR with its request ID and the class, never the message`() =
        sinkTest {
            ledger.bad = { true }
            val sink = sink()

            sink.record(event(7))
            runCurrent()

            val line = lines(Level.ERROR).single { "refused by" in it }
            assertTrue(
                event(7)
                    .call.id.request
                    .toString() in line && "IllegalStateException" in line,
            ) { line }
            assertFalse(log.list.any { "canary-driver-message" in it.formattedMessage || it.throwableProxy != null })
        }

    // The exception says nothing about this writer's own job, so it must not end it.
    @Test
    fun `a CancellationException that is not the writer's own costs its event, never the writer`() =
        sinkTest {
            ledger.bad = { if (it == event(1)) throw CancellationException("a pool that closed") else false }
            val sink = sink()

            sink.record(event(1))
            runCurrent()
            sink.record(event(2))
            runCurrent()

            assertEquals(1, sink.lost(LossReason.REFUSED))
            assertEquals(1, sink.stats().written)
        }

    @Test
    fun `an outage in the middle of the one-by-one appends loses nothing either`() =
        sinkTest {
            ledger.latency = 10.milliseconds
            ledger.bad = { it == event(2) }
            val sink = sink()
            sink.record(event(1))
            runCurrent()
            sink.recordAll(2..5)
            // Event 1, the batch, event 2 alone, and then the ledger goes away.
            advanceTimeBy(31.milliseconds)
            ledger.store.available = false
            advanceTimeBy(1.seconds)
            ledger.store.available = true
            advanceTimeBy(5.seconds)

            assertEquals(4, sink.stats().written)
            assertEquals(1, sink.lost(LossReason.REFUSED))
            sink.assertBalanced()
        }

    @Test
    fun `close writes the queue`() =
        sinkTest {
            ledger.latency = 100.milliseconds
            val sink = sink(capacity = 2000)
            sink.recordAll(1..1200)

            sink.stop()

            assertEquals(1200, sink.stats().written)
            assertEquals(1200, ledger.store.rows().size)
            assertTrue(currentTime < 1000) { "$currentTime ms" }
            sink.assertBalanced()
            assertTrue(lines(Level.ERROR).isEmpty()) { lines(Level.ERROR).toString() }
        }

    @Test
    fun `with a dead ledger close ends at the shutdown timeout and counts the batch and the queue`() =
        sinkTest {
            ledger.store.available = false
            val sink = sink(capacity = 700)
            sink.record(event(1))
            runCurrent()
            sink.recordAll(2..701)

            sink.stop()

            assertEquals(SHUTDOWN.inWholeMilliseconds, currentTime)
            assertEquals(701, sink.lost(LossReason.SHUTDOWN))
            assertEquals(0, sink.stats().waiting)
            sink.assertBalanced()
            assertEquals(
                listOf("Usage events lost: reason=shutdown lost=701 sinceStart=701"),
                lines(Level.ERROR),
            )
        }

    @Test
    fun `every event after close is counted as closed and logged`() =
        sinkTest {
            val sink = sink()
            sink.stop()

            sink.recordAll(1..50)

            assertEquals(50, sink.lost(LossReason.CLOSED))
            sink.assertLossesLogged()
            sink.assertBalanced()
        }

    @RepeatedTest(20)
    fun `events recorded by many threads while the sink closes are written or logged as lost`() {
        val sink = BufferedUsageSink(ledger, BufferedUsageSinkConfig(100, SHUTDOWN))
        val started = CountDownLatch(THREADS)
        val recorders =
            List(THREADS) { index ->
                thread {
                    started.countDown()
                    repeat(EVENTS_PER_THREAD) { sink.record(event(index * EVENTS_PER_THREAD + it + 1)) }
                }
            }
        started.await()

        sink.close()
        recorders.forEach { it.join() }

        assertEquals((THREADS * EVENTS_PER_THREAD).toLong(), sink.stats().recorded)
        sink.assertLossesLogged()
        sink.assertBalanced()
    }

    @Test
    fun `closing twice is safe`() =
        sinkTest {
            val sink = sink()
            sink.record(event(1))

            sink.stop()
            sink.stop()

            assertEquals(1, sink.stats().written)
            sink.assertBalanced()
        }

    @Test
    fun `close blocks until the queue is written, on real threads`() {
        val sink = BufferedUsageSink(ledger, BufferedUsageSinkConfig(1000, SHUTDOWN))
        ledger.latency = 20.milliseconds
        sink.recordAll(1..600)

        sink.close()
        sink.close()

        assertEquals(600, sink.stats().written)
    }

    @Test
    fun `an error that ends the writer is logged, and no later event is lost in silence`() {
        val failing =
            object : UsageLedgerPort {
                override suspend fun append(events: List<UsageEvent>) = throw NoClassDefFoundError("canary/Missing")
            }
        val sink = BufferedUsageSink(failing, BufferedUsageSinkConfig(1000, SHUTDOWN))

        sink.record(event(1))
        runBlocking {
            withTimeout(5.seconds) { while (lines(Level.ERROR).none { "writer stopped" in it }) delay(5.milliseconds) }
        }
        // The process goes on, so the limit of one line a minute holds until close.
        List(THREADS) { thread { sink.recordAll(1..EVENTS_PER_THREAD) } }.forEach { it.join() }

        assertEquals((THREADS * EVENTS_PER_THREAD).toLong(), sink.lost(LossReason.CLOSED))
        assertEquals(1, sink.lost(LossReason.SHUTDOWN))
        assertEquals(1, lines(Level.ERROR).count { "reason=closed" in it }) { lines(Level.ERROR).toString() }
        sink.close()
        sink.assertLossesLogged()
        sink.assertBalanced()
    }

    @Test
    fun `losses are one line a minute per reason, and a success does not reset the limit`() =
        sinkTest {
            ledger.latency = 1.milliseconds
            ledger.bad = { it.call.id == event(9000).call.id }
            val sink = sink(capacity = 1)

            // Each round overflows the queue once, refuses an event, and then succeeds.
            fun overflow() {
                sink.record(event(9000))
                runCurrent()
                sink.recordAll(1..3)
            }
            repeat(10) {
                overflow()
                advanceTimeBy(1.seconds)
            }
            assertEquals(1, lines(Level.ERROR).count { "reason=buffer_full" in it })
            assertEquals(1, lines(Level.ERROR).count { "reason=refused" in it })
            advanceTimeBy(1.minutes)
            overflow()
            advanceTimeBy(1.seconds)

            val overflows = lines(Level.ERROR).filter { "reason=buffer_full" in it }
            assertEquals("Usage events lost: reason=buffer_full lost=2 sinceStart=2", overflows.first())
            assertEquals("Usage events lost: reason=buffer_full lost=20 sinceStart=22", overflows.last())
            assertEquals(2, overflows.size)
        }

    @Test
    fun `close reports at once what the limit held back, and nothing twice`() =
        sinkTest {
            ledger.bad = { true }
            val sink = sink()
            sink.record(event(1))
            runCurrent()
            sink.record(event(2))
            runCurrent()

            sink.stop()
            sink.stop()

            assertEquals(
                listOf(
                    "Usage events lost: reason=refused lost=1 sinceStart=1",
                    "Usage events lost: reason=refused lost=1 sinceStart=2",
                ),
                lines(Level.ERROR).filter { "Usage events lost" in it },
            )
        }

    @Test
    fun `an outage is one WARN and one INFO, with its length and the events that waited`() =
        sinkTest {
            val sink = sink()
            ledger.store.available = false
            sink.record(event(1))
            runCurrent()
            sink.recordAll(2..3)
            advanceTimeBy(20.seconds)
            ledger.store.available = true
            advanceTimeBy(20.seconds)

            assertEquals(1, lines(Level.WARN).size) { lines(Level.WARN).toString() }
            val recovery = lines(Level.INFO).single()
            assertTrue("waiting=3" in recovery && "after=2" in recovery) { recovery }
            assertTrue(lines(Level.ERROR).isEmpty())
        }

    private companion object {
        const val THREADS = 8
        const val EVENTS_PER_THREAD = 200
        val SHUTDOWN = 5.seconds
        val LOSS_LINE = Regex("""Usage events lost: reason=(\w+) lost=(-?\d+) sinceStart=\d+""")
    }
}
