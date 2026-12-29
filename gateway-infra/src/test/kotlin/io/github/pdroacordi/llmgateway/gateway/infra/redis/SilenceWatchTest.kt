package io.github.pdroacordi.llmgateway.gateway.infra.redis

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

class SilenceWatchTest {
    private val time = TestTimeSource()
    private val watch = SilenceWatch(time, 5.seconds)

    @Test
    fun `a peer is given up when nothing was heard for five seconds after a timeout`() {
        assertFalse(watch.timedOut())
        time += 4_999.milliseconds
        assertFalse(watch.timedOut())
        time += 1.milliseconds

        assertTrue(watch.timedOut())
    }

    @Test
    fun `anything heard starts it again, however many commands time out`() {
        repeat(20) {
            assertFalse(watch.timedOut())
            time += 4.seconds
            assertFalse(watch.timedOut())
            watch.heard()
            time += 4.seconds
        }
    }

    @Test
    fun `a new connection gets the whole time`() {
        watch.timedOut()
        time += 5.seconds
        assertTrue(watch.timedOut())

        assertFalse(watch.timedOut())
        time += 4.seconds
        assertFalse(watch.timedOut())
    }

    @Test
    fun `of many callers one is told`() {
        watch.timedOut()
        time += 5.seconds
        val told = AtomicInteger()

        List(16) { thread { if (watch.timedOut()) told.incrementAndGet() } }.forEach { it.join() }

        assertEquals(1, told.get())
    }
}
