package io.github.pdroacordi.llmgateway.gateway.core.ratelimit

import io.github.pdroacordi.llmgateway.gateway.core.chat.TokenCount
import io.github.pdroacordi.llmgateway.gateway.core.team.TeamId
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.time.Duration
import kotlin.time.Duration.Companion.ZERO
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime
import kotlin.uuid.Uuid

/**
 * What every caller of [RateLimiterPort] relies on, run against the fake and the Redis script, so their arithmetic
 * cannot drift. A behaviour goes here, never in one subclass. Limits are small: a real clock drains less than one unit
 * in [slack].
 */
abstract class RateLimiterContract {
    /** An empty limiter, created once per test. */
    protected abstract fun limiter(): RateLimiterPort

    /** Makes the limiter's time pass. */
    protected abstract suspend fun advance(duration: Duration)

    /** The most a real clock adds during a test; zero on a fake one. */
    protected abstract val slack: Duration

    /** RL-02's reservation: [tokens] must fit and are added. */
    protected abstract suspend fun reserve(
        limits: TeamLimits,
        tokens: Long,
    ): Admission

    /** RL-02's settlement: nothing must fit; negative gives back. */
    protected abstract suspend fun settle(
        limits: TeamLimits,
        difference: Long,
    )

    private val limiter: RateLimiterPort by lazy { limiter() }

    private suspend fun admit(limits: TeamLimits): Admission = limiter.admit(TEAM, limits)

    private suspend fun admitted(limits: TeamLimits): Admission.Admitted = admit(limits) as Admission.Admitted

    private suspend fun refused(limits: TeamLimits): Admission.Refused = admit(limits) as Admission.Refused

    private suspend fun charge(
        limits: TeamLimits,
        tokens: Long,
    ) {
        assertTrue(limiter.charge(TEAM, limits, TokenCount(tokens)))
    }

    private fun assertTime(
        expected: Duration,
        actual: Duration,
        allowed: Duration = slack,
    ) {
        // Rounding up a double can add a millisecond.
        val range = expected - allowed..expected + 1.milliseconds
        assertTrue(actual in range) { "expected $range: $actual" }
    }

    @Test
    fun `N of N pass, counting down, and the next is refused`() =
        runBlocking {
            val remaining = List(5) { admitted(FIVE_REQUESTS).requests?.remaining }

            assertEquals(listOf(4L, 3L, 2L, 1L, 0L), remaining)
            val refused = refused(FIVE_REQUESTS)
            assertEquals(LimitKind.REQUESTS, refused.by)
            assertEquals(0L, refused.requests?.remaining)
            assertEquals(5L, refused.requests?.limit)
            assertTime(60.seconds, checkNotNull(refused.requests).resetsIn)
        }

    @Test
    fun `a call sent at the end of the wait passes, and one just before it does not`() =
        runBlocking {
            repeat(5) { admitted(FIVE_REQUESTS) }
            val wait = refused(FIVE_REQUESTS).retryAfter
            assertTime(12.seconds, wait)

            val early = 1.milliseconds + slack
            advance(wait - early)
            assertTime(early, refused(FIVE_REQUESTS).retryAfter)

            advance(early)
            assertEquals(0L, admitted(FIVE_REQUESTS).requests?.remaining)
        }

    @Test
    fun `half a minute gives back half the limit and a minute all of it`() =
        runBlocking {
            val ten = TeamLimits(RequestsPerMinute(10), null)
            repeat(10) { admitted(ten) }

            advance(30.seconds)
            assertEquals(4L, admitted(ten).requests?.remaining)

            advance(60.seconds)
            val idle = checkNotNull(admitted(ten).requests)
            assertEquals(9L, idle.remaining)
            assertTime(6.seconds, idle.resetsIn)
        }

    @Test
    fun `a refusal for tokens takes no request`() =
        runBlocking {
            charge(BOTH, 10)

            repeat(3) { assertEquals(LimitKind.TOKENS, refused(BOTH).by) }

            advance(6.seconds + slack)
            assertEquals(4L, admitted(BOTH).requests?.remaining)
        }

    @Test
    fun `a refusal for requests changes nothing`() =
        runBlocking {
            repeat(5) { admitted(BOTH) }
            val first = refused(BOTH)

            repeat(3) { refused(BOTH) }

            val last = refused(BOTH)
            assertEquals(LimitKind.REQUESTS, last.by)
            assertTime(first.retryAfter, last.retryAfter)
            assertEquals(first.tokens, last.tokens)
        }

    @Test
    fun `with both used up the longer wait names the kind`() =
        runBlocking {
            repeat(5) { admitted(BOTH) }
            charge(BOTH, 10)
            // One request comes back in 12 s, one token in 6 s.
            assertEquals(LimitKind.REQUESTS, refused(BOTH).by)

            charge(BOTH, 10)
            val refused = refused(BOTH)
            assertEquals(LimitKind.TOKENS, refused.by)
            assertTime(66.seconds, refused.retryAfter)
        }

    @Test
    fun `an admission shows the tokens left and takes none`() =
        runBlocking {
            charge(BOTH, 4)

            repeat(2) {
                val tokens = checkNotNull(admitted(BOTH).tokens)
                assertEquals(6L, tokens.remaining)
                assertTime(24.seconds, tokens.resetsIn)
            }
        }

    @Test
    fun `a charge past the limit is debt that drains at the limit's rate`() =
        runBlocking {
            charge(TEN_TOKENS, 25)
            val owing = refused(TEN_TOKENS)
            assertEquals(LimitState(10, 0, checkNotNull(owing.tokens).resetsIn), owing.tokens)
            assertTime(150.seconds, checkNotNull(owing.tokens).resetsIn)
            assertTime(96.seconds, owing.retryAfter)

            advance(60.seconds)
            assertTime(36.seconds, refused(TEN_TOKENS).retryAfter)

            advance(36.seconds)
            assertEquals(1L, admitted(TEN_TOKENS).tokens?.remaining)
        }

    @Test
    fun `use past the cap is forgiven, so a wait is under six minutes`() =
        runBlocking {
            charge(TEN_TOKENS, 1_000_000)

            val refused = refused(TEN_TOKENS)

            assertTime(6.minutes, checkNotNull(refused.tokens).resetsIn)
            assertTime(306.seconds, refused.retryAfter)
        }

    @Test
    fun `a limit the team does not have is not counted and has no state`() =
        runBlocking {
            assertEquals(null, admitted(FIVE_REQUESTS).tokens)
            assertEquals(null, admitted(TEN_TOKENS).requests)
            charge(FIVE_REQUESTS, 1_000)

            assertEquals(10L, admitted(TEN_TOKENS).tokens?.remaining)
        }

    @Test
    fun `a limit a call does not name keeps its use, which drains until it is named again`() =
        runBlocking {
            charge(TEN_TOKENS, 25)
            assertEquals(4L, admitted(FIVE_REQUESTS).requests?.remaining)
            assertTime(96.seconds, refused(TEN_TOKENS).retryAfter)

            advance(60.seconds)
            repeat(5) { admitted(FIVE_REQUESTS) }

            assertTime(36.seconds, refused(TEN_TOKENS).retryAfter)
            assertEquals(LimitKind.REQUESTS, refused(FIVE_REQUESTS).by)
        }

    @Test
    fun `a clock that steps back drains nothing for that step, and time counts on from there`() =
        runBlocking {
            repeat(5) { admitted(FIVE_REQUESTS) }

            advance(-1.hours)
            assertTime(12.seconds, refused(FIVE_REQUESTS).retryAfter)

            advance(12.seconds + slack)
            assertEquals(0L, admitted(FIVE_REQUESTS).requests?.remaining)

            advance(-1.hours)
            charge(BOTH, 4)
            assertEquals(6L, (reserve(TEN_TOKENS, 0) as Admission.Admitted).tokens?.remaining)
        }

    @Test
    fun `refusals however close together do not slow the drain`() =
        runBlocking {
            val one = TeamLimits(null, TokensPerMinute(1))
            charge(one, 1)

            // A third of the time that drains the smallest amount stored.
            val took =
                measureTime {
                    repeat(3_000) {
                        advance(20.microseconds)
                        refused(one)
                    }
                }

            assertTime(60.seconds - 60.milliseconds, refused(one).retryAfter, took + slack)
        }

    @Test
    fun `a raised limit gives room at once`() =
        runBlocking {
            repeat(5) { admitted(FIVE_REQUESTS) }
            refused(FIVE_REQUESTS)

            assertEquals(4L, admitted(TeamLimits(RequestsPerMinute(10), null)).requests?.remaining)
        }

    @Test
    fun `a lowered limit refuses, for at most six minutes`() =
        runBlocking {
            charge(TeamLimits(null, TokensPerMinute(1_000)), 1_000)

            assertTime(306.seconds, refused(TEN_TOKENS).retryAfter)
        }

    @Test
    fun `one per minute`() =
        runBlocking {
            val one = TeamLimits(RequestsPerMinute(1), TokensPerMinute(1))
            assertEquals(0L, admitted(one).requests?.remaining)

            val refused = refused(one)

            assertEquals(LimitKind.REQUESTS, refused.by)
            assertTime(60.seconds, refused.retryAfter)
        }

    @Test
    fun `the largest limits`() =
        runBlocking {
            val most = TeamLimits(RequestsPerMinute(RequestsPerMinute.MAX), TokensPerMinute(TokensPerMinute.MAX))
            val first = admitted(most)
            assertEquals(999_999L, first.requests?.remaining)
            assertEquals(1_000_000_000L, first.tokens?.remaining)
            charge(most, Long.MAX_VALUE / 2)

            val refused = refused(most)

            assertEquals(LimitKind.TOKENS, refused.by)
            assertTime(6.minutes, checkNotNull(refused.tokens).resetsIn)
            assertTime(5.minutes, refused.retryAfter)
        }

    @Test
    fun `ten thousand small steps of time equal one large one`() =
        runBlocking {
            val six = TeamLimits(null, TokensPerMinute(6))
            charge(six, 6)

            val took =
                measureTime {
                    repeat(10_000) {
                        advance(3.milliseconds)
                        charge(six, 0)
                    }
                }

            val left = checkNotNull(admitted(six).tokens)
            // Each step rounds to a millionth of a token, which is 0.01 ms at this rate.
            assertTime(30.seconds + 5.milliseconds, left.resetsIn, took + slack + 10.milliseconds)
        }

    @Test
    fun `two teams share nothing`() =
        runBlocking {
            repeat(5) { admitted(FIVE_REQUESTS) }
            refused(FIVE_REQUESTS)

            val other = limiter.admit(OTHER_TEAM, FIVE_REQUESTS) as Admission.Admitted

            assertEquals(4L, other.requests?.remaining)
        }

    @Test
    fun `a reservation that fits is taken and one that does not takes nothing`() =
        runBlocking {
            assertEquals(3L, (reserve(TEN_TOKENS, 7) as Admission.Admitted).tokens?.remaining)

            val refused = reserve(TEN_TOKENS, 4) as Admission.Refused

            assertEquals(LimitKind.TOKENS, refused.by)
            assertTime(6.seconds, refused.retryAfter)
            assertEquals(0L, (reserve(TEN_TOKENS, 3) as Admission.Admitted).tokens?.remaining)
        }

    @Test
    fun `a settlement gives back, and never below nothing in use`() =
        runBlocking {
            reserve(TEN_TOKENS, 10)
            settle(TEN_TOKENS, -4)
            assertEquals(4L, admitted(TEN_TOKENS).tokens?.remaining)

            settle(TEN_TOKENS, -1_000)

            assertEquals(LimitState(10, 10, ZERO), admitted(TEN_TOKENS).tokens)
            assertEquals(5L, (reserve(TEN_TOKENS, 5) as Admission.Admitted).tokens?.remaining)
        }

    protected companion object {
        val TEAM = TeamId(Uuid.parse("01900000-0000-7000-8000-0000000000a1"))
        val OTHER_TEAM = TeamId(Uuid.parse("01900000-0000-7000-8000-0000000000a2"))
        val FIVE_REQUESTS = TeamLimits(RequestsPerMinute(5), null)
        val TEN_TOKENS = TeamLimits(null, TokensPerMinute(10))
        val BOTH = TeamLimits(RequestsPerMinute(5), TokensPerMinute(10))
    }
}
