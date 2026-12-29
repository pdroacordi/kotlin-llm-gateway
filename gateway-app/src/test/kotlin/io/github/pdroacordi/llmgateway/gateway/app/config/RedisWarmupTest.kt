package io.github.pdroacordi.llmgateway.gateway.app.config

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class RedisWarmupTest {
    private var attempts = 0

    private fun TestScope.warmup(attempt: suspend () -> Boolean): RedisWarmup =
        RedisWarmup(2.seconds, StandardTestDispatcher(testScheduler)) {
            attempts += 1
            attempt()
        }

    @Test
    fun `an attempt that hangs holds the start for the timeout only`() =
        runTest {
            assertFalse(warmup { awaitCancellation() }.first())

            assertEquals(2.seconds.inWholeMilliseconds, currentTime)
        }

    @Test
    fun `it tries every second until one attempt succeeds, and then never again`() =
        runTest {
            val warmup = warmup { attempts == 4 }
            assertFalse(warmup.first())

            warmup.retry()
            advanceTimeBy(2.seconds)
            assertEquals(2, attempts)
            advanceTimeBy(10.minutes)

            assertEquals(4, attempts)
        }

    @Test
    fun `it stops when the context closes`() =
        runTest {
            val warmup = warmup { false }
            warmup.retry()
            advanceTimeBy(2.5.seconds)

            warmup.destroy()
            advanceTimeBy(1.minutes)

            assertEquals(2, attempts)
        }
}
