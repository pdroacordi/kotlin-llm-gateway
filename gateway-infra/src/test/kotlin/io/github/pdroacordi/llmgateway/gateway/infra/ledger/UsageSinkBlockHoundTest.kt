package io.github.pdroacordi.llmgateway.gateway.infra.ledger

import io.github.pdroacordi.llmgateway.gateway.core.cost.TestEvents
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.reactor.asCoroutineDispatcher
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import reactor.core.scheduler.Schedulers
import java.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Threads that must not block meet at the queue. BlockHound does not watch `Dispatchers.Default`
 * (docs/knowledge/gotchas/blockhound-does-not-watch-dispatchers-default.md), so the recording threads are Reactor's.
 */
class UsageSinkBlockHoundTest {
    private val scheduler = Schedulers.newParallel("usage-sink", THREADS)
    private val event = TestEvents.priced(1)

    @AfterEach
    fun dispose() {
        scheduler.dispose()
    }

    private fun recordFromEveryThread(
        sink: BufferedUsageSink,
        eventsPerThread: Int,
    ) {
        Flux
            .range(0, THREADS)
            .flatMap({
                Mono.fromRunnable<Void> { repeat(eventsPerThread) { sink.record(event) } }.subscribeOn(scheduler)
            }, THREADS)
            .blockLast(Duration.ofMinutes(1))
    }

    /** With room for every event, and with a queue that is full most of the time. */
    private fun assertRecordsWithoutBlocking(writer: CoroutineDispatcher) {
        assertRecordsWithoutBlocking(writer, capacity = THREADS * EVENTS, overflows = false)
        assertRecordsWithoutBlocking(writer, capacity = 1000, overflows = true)
    }

    private fun assertRecordsWithoutBlocking(
        writer: CoroutineDispatcher,
        capacity: Int,
        overflows: Boolean,
    ) {
        val sink = BufferedUsageSink(ScriptedLedger(), BufferedUsageSinkConfig(capacity, 30.seconds), writer)

        recordFromEveryThread(sink, EVENTS)
        sink.close()

        val stats = sink.stats()
        assertEquals((THREADS * EVENTS).toLong(), stats.recorded)
        assertEquals(stats.recorded, stats.written + stats.duplicates + stats.lost.values.sum())
        assertEquals(overflows, stats.lost.getValue(LossReason.BUFFER_FULL) > 0) { "$stats" }
    }

    @Test
    @Suppress("InjectDispatcher")
    fun `threads that record at the same time never block, with room and with a full queue`() {
        assertRecordsWithoutBlocking(Dispatchers.Default)
    }

    @Test
    fun `the writer never blocks a thread either`() {
        val watched = Schedulers.newParallel("usage-writer", 1)
        try {
            assertRecordsWithoutBlocking(watched.asCoroutineDispatcher())
        } finally {
            watched.dispose()
        }
    }

    @Test
    fun `recording after close never blocks, although it logs`() {
        val sink = BufferedUsageSink(ScriptedLedger(), BufferedUsageSinkConfig(1000, 5.seconds))
        sink.close()

        recordFromEveryThread(sink, EVENTS)

        assertEquals((THREADS * EVENTS).toLong(), sink.stats().lost.getValue(LossReason.CLOSED))
    }

    private companion object {
        const val THREADS = 32
        const val EVENTS = 5_000
    }
}
