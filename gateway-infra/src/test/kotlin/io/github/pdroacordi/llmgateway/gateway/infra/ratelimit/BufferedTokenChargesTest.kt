package io.github.pdroacordi.llmgateway.gateway.infra.ratelimit

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.github.pdroacordi.llmgateway.gateway.core.chat.TokenCount
import io.github.pdroacordi.llmgateway.gateway.core.chat.Usage
import io.github.pdroacordi.llmgateway.gateway.core.cost.TestEvents
import io.github.pdroacordi.llmgateway.gateway.core.cost.UsageEvent
import io.github.pdroacordi.llmgateway.gateway.core.ratelimit.Admission
import io.github.pdroacordi.llmgateway.gateway.core.ratelimit.RateLimiterPort
import io.github.pdroacordi.llmgateway.gateway.core.ratelimit.TeamLimits
import io.github.pdroacordi.llmgateway.gateway.core.ratelimit.TeamRateLimiter
import io.github.pdroacordi.llmgateway.gateway.core.ratelimit.TokensPerMinute
import io.github.pdroacordi.llmgateway.gateway.core.team.InMemoryTeamStore
import io.github.pdroacordi.llmgateway.gateway.core.team.TeamId
import io.github.pdroacordi.llmgateway.gateway.core.team.TeamSettingsBook
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.testTimeSource
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

/** On virtual time: the writer runs on the test's scheduler, so nothing happens until the clock moves. */
@OptIn(ExperimentalCoroutinesApi::class)
class BufferedTokenChargesTest {
    /** Keeps each charge asked for, then answers as [answer] says. */
    private class ScriptedLimiter : RateLimiterPort {
        val asked = mutableListOf<Pair<TeamId, Long>>()
        var answer: suspend () -> Boolean = { true }

        override suspend fun admit(
            team: TeamId,
            limits: TeamLimits,
        ): Admission = error("not asked here")

        override suspend fun charge(
            team: TeamId,
            limits: TeamLimits,
            tokens: TokenCount,
        ): Boolean {
            asked += team to tokens.value
            return answer()
        }
    }

    private val port = ScriptedLimiter()
    private val opened = mutableListOf<BufferedTokenCharges>()
    private val log = ListAppender<ILoggingEvent>()
    private val logger = LoggerFactory.getLogger(BufferedTokenCharges::class.java) as Logger
    private val team = TeamId(Uuid.random())
    private val other = TeamId(Uuid.random())

    @BeforeEach
    fun listen() {
        log.start()
        logger.addAppender(log)
    }

    @AfterEach
    fun stopListening() {
        logger.detachAppender(log)
    }

    private fun chargeTest(body: suspend TestScope.() -> Unit) =
        runTest {
            try {
                body()
            } finally {
                opened.forEach { it.stop() }
            }
        }

    private fun TestScope.charges(tokenLimit: Long? = 1_000): BufferedTokenCharges {
        val limits = TeamLimits(null, tokenLimit?.let(::TokensPerMinute))
        val limiter = TeamRateLimiter(TeamSettingsBook(InMemoryTeamStore()), port, limits)
        return BufferedTokenCharges(limiter, StandardTestDispatcher(testScheduler), testTimeSource).also {
            opened += it
            runCurrent()
        }
    }

    private fun event(
        tokens: Long,
        of: TeamId = team,
    ): UsageEvent {
        val event = TestEvents.priced(1)
        return event.copy(call = event.call.copy(team = of), usage = Usage(TokenCount(tokens - 1), TokenCount(1)))
    }

    private fun BufferedTokenCharges.assertBalanced() {
        val stats = stats()
        assertEquals(stats.recorded, stats.run { charged + waiting + lost.values.sum() }) { "$stats" }
    }

    private fun BufferedTokenCharges.lost(reason: ChargeLoss): Long = stats().lost.getValue(reason)

    private fun lines(): List<String> = log.list.map { "${it.level} ${it.formattedMessage}" }

    @Test
    fun `a call is charged its total tokens once, at once`() =
        chargeTest {
            val charges = charges()

            charges.record(event(30))
            runCurrent()

            assertEquals(listOf(team to 30L), port.asked)
            assertEquals(0, currentTime)
            assertEquals(TokenChargeStats(1, 1, 0, ChargeLoss.entries.associateWith { 0L }), charges.stats())
        }

    @Test
    fun `what waits is added up, one charge a team`() =
        chargeTest {
            port.answer = {
                delay(50.milliseconds)
                true
            }
            val charges = charges()
            charges.record(event(1))
            runCurrent()

            charges.record(event(10))
            charges.record(event(5, other))
            charges.record(event(20))
            assertEquals(4, charges.stats().waiting)
            advanceTimeBy(1.seconds)

            assertEquals(listOf(team to 1L, team to 30L, other to 5L), port.asked)
            assertEquals(4, charges.stats().charged)
            charges.assertBalanced()
        }

    @Test
    fun `unknown usage and a team with no token limit are not recorded`() =
        chargeTest {
            val limited = charges()
            val unlimited = charges(tokenLimit = null)

            limited.record(TestEvents.unknown(1))
            unlimited.record(event(30))
            runCurrent()

            assertEquals(emptyList<Any>(), port.asked)
            assertEquals(0, limited.stats().recorded + unlimited.stats().recorded)
        }

    @Test
    fun `a failed charge is counted and never repeated`() =
        chargeTest {
            val charges = charges()
            port.answer = { false }
            charges.record(event(30))
            runCurrent()
            port.answer = { error("a bug") }
            charges.record(event(31))
            advanceTimeBy(1.minutes)
            port.answer = { true }
            charges.record(event(32))
            advanceTimeBy(1.minutes)

            assertEquals(listOf(30L, 31L, 32L), port.asked.map { it.second })
            assertEquals(2, charges.lost(ChargeLoss.FAILED))
            assertEquals(1, charges.stats().charged)
            charges.assertBalanced()
        }

    @Test
    fun `a full buffer drops and counts, and says so once a minute whatever succeeds between`() =
        chargeTest {
            port.answer = { awaitCancellation() }
            val charges = charges()
            charges.record(event(1))
            runCurrent()

            repeat(BufferedTokenCharges.CAPACITY + 3) { charges.record(event(1)) }

            assertEquals(0, currentTime)
            assertEquals(3, charges.lost(ChargeLoss.BUFFER_FULL))
            charges.assertBalanced()
            advanceTimeBy(59.seconds)
            charges.record(event(1))
            assertEquals(
                listOf("WARN Token charges lost: reason=buffer_full lost=1 sinceStart=1"),
                lines(),
            )
            advanceTimeBy(1.seconds)
            charges.record(event(1))
            assertEquals(
                "WARN Token charges lost: reason=buffer_full lost=4 sinceStart=5",
                lines().last(),
            )
            assertEquals(2, lines().size)
        }

    @Test
    fun `a success does not reset the minute`() =
        chargeTest {
            val charges = charges()
            repeat(3) {
                // The writer has not run yet: it was given one, the buffer holds the rest, and the last finds it full.
                repeat(BufferedTokenCharges.CAPACITY + 2) { charges.record(event(1)) }
                advanceTimeBy(1.seconds)
            }

            assertEquals(3L * (BufferedTokenCharges.CAPACITY + 1), charges.stats().charged)
            assertEquals(3, charges.lost(ChargeLoss.BUFFER_FULL))
            assertEquals(1, lines().size) { "${lines()}" }
        }

    @Test
    fun `close charges what waits, and a later event is lost`() =
        chargeTest {
            val charges = charges()
            charges.record(event(30))

            charges.stop()
            charges.record(event(31))

            assertEquals(listOf(team to 30L), port.asked)
            assertEquals(1, charges.lost(ChargeLoss.CLOSED))
            charges.assertBalanced()
        }

    @Test
    fun `close ends within a second with a dead limiter, and counts what it left`() =
        chargeTest {
            port.answer = { awaitCancellation() }
            val charges = charges()
            charges.record(event(1))
            runCurrent()
            repeat(3) { charges.record(event(1, other)) }
            val before = currentTime

            charges.stop()

            assertEquals(1.seconds.inWholeMilliseconds, currentTime - before)
            assertEquals(4, charges.lost(ChargeLoss.SHUTDOWN))
            assertEquals(0, charges.stats().waiting)
            charges.assertBalanced()
            assertEquals(listOf("WARN Token charges lost: reason=shutdown lost=4 sinceStart=4"), lines())
        }

    @Test
    fun `close says how many calls the limiter did not confirm`() =
        chargeTest {
            port.answer = {
                delay(100.milliseconds)
                false
            }
            val charges = charges()
            repeat(200) { charges.record(event(1)) }
            advanceTimeBy(1.minutes)
            assertEquals(emptyList<String>(), lines())
            repeat(3) { charges.record(event(1, other)) }

            charges.stop()

            assertEquals(203, charges.lost(ChargeLoss.FAILED))
            assertEquals(
                listOf("WARN Token charges not confirmed by Redis since the start: calls=203"),
                lines(),
            )
            charges.assertBalanced()
        }

    @Test
    fun `a stop in the middle of a batch counts the charged and the left apart`() =
        chargeTest {
            var calls = 0
            port.answer = { if (++calls == 1) true else awaitCancellation() }
            val charges = charges()
            charges.record(event(1))
            charges.record(event(1, other))
            runCurrent()

            charges.stop()

            assertEquals(1, charges.stats().charged)
            assertEquals(1, charges.lost(ChargeLoss.SHUTDOWN))
            charges.assertBalanced()
        }

    @Test
    fun `a count no call can have neither throws nor overflows`() =
        chargeTest {
            val charges = charges()
            val huge = event(1).copy(usage = Usage(TokenCount(Long.MAX_VALUE), TokenCount(Long.MAX_VALUE)))

            repeat(3) { charges.record(huge) }
            runCurrent()

            assertEquals(3, charges.stats().charged)
        }
}
