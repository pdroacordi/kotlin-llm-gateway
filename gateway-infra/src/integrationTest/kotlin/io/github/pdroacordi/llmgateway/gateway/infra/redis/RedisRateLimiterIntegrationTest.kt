package io.github.pdroacordi.llmgateway.gateway.infra.redis

import io.github.pdroacordi.llmgateway.gateway.core.chat.TokenCount
import io.github.pdroacordi.llmgateway.gateway.core.ratelimit.Admission
import io.github.pdroacordi.llmgateway.gateway.core.ratelimit.LimitKind
import io.github.pdroacordi.llmgateway.gateway.core.ratelimit.RateLimiterContract
import io.github.pdroacordi.llmgateway.gateway.core.ratelimit.RateLimiterPort
import io.github.pdroacordi.llmgateway.gateway.core.ratelimit.TeamLimits
import io.github.pdroacordi.llmgateway.gateway.core.ratelimit.TokensPerMinute
import io.lettuce.core.cluster.SlotHash
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

class RedisRateLimiterIntegrationTest : RateLimiterContract() {
    private val limiter = RedisRateLimiter(CONNECTION, TestRedis.PATIENT)
    private val script = RateLimitScript(CONNECTION, TestRedis.PATIENT)

    override val slack: Duration = 2.seconds

    @BeforeEach
    fun empty() {
        TestRedis.commands.del(KEY, "llmgw:rl:{$OTHER_TEAM}")
    }

    override fun limiter(): RateLimiterPort = limiter

    // For the script, a write that is older is the same as time that has passed.
    override suspend fun advance(duration: Duration) {
        listOf("ra", "ta").filter { TestRedis.commands.hexists(KEY, it) }.forEach {
            TestRedis.commands.hincrby(KEY, it, -duration.inWholeMicroseconds)
        }
    }

    override suspend fun reserve(
        limits: TeamLimits,
        tokens: Long,
    ): Admission = script.run(KEY, limits, BucketStep(needTokens = tokens, addTokens = tokens))

    override suspend fun settle(
        limits: TeamLimits,
        difference: Long,
    ) {
        script.run(KEY, limits, BucketStep(addTokens = difference))
    }

    private fun assertExpiresIn(expected: Duration) {
        val milliseconds = TestRedis.commands.pttl(KEY)
        val range = (expected - slack).inWholeMilliseconds..expected.inWholeMilliseconds + 1
        assertTrue(milliseconds in range) { "expected $range: $milliseconds" }
    }

    @Test
    fun `a bucket expires one second after both limits are drained`() =
        runBlocking {
            limiter.admit(TEAM, BOTH)
            assertExpiresIn(12.seconds + 1.seconds)

            limiter.charge(TEAM, BOTH, TokenCount(5))
            assertExpiresIn(30.seconds + 1.seconds)

            limiter.charge(TEAM, BOTH, TokenCount(1_000_000))
            assertExpiresIn(6.minutes + 1.seconds)
        }

    @Test
    fun `an idle bucket is no key`() =
        runBlocking {
            limiter.charge(TEAM, TEN_TOKENS, TokenCount(5))
            settle(TEN_TOKENS, -5)

            assertEquals(0L, TestRedis.commands.exists(KEY))
        }

    // Writing would round away a drain under the six decimals stored, and the team would wait for ever.
    @Test
    fun `a refusal writes nothing while the clock and the expiry fit`() =
        runBlocking {
            limiter.charge(TEAM, BOTH, TokenCount(20))
            val before = TestRedis.commands.hgetall(KEY)
            val expiry = TestRedis.commands.pexpiretime(KEY)

            repeat(100) { assertTrue(limiter.admit(TEAM, BOTH) is Admission.Refused) }

            assertEquals(before, TestRedis.commands.hgetall(KEY))
            assertEquals(expiry, TestRedis.commands.pexpiretime(KEY))
        }

    @Test
    fun `a refusal on a lowered limit makes the key live until the new reset, once`() =
        runBlocking {
            limiter.charge(TEAM, TeamLimits(null, TokensPerMinute(1_000)), TokenCount(500))
            assertExpiresIn(30.seconds + 1.seconds)

            assertTrue(limiter.admit(TEAM, TEN_TOKENS) is Admission.Refused)
            assertExpiresIn(6.minutes + 1.seconds)

            val expiry = TestRedis.commands.pexpiretime(KEY)
            repeat(100) { limiter.admit(TEAM, TEN_TOKENS) }
            assertEquals(expiry, TestRedis.commands.pexpiretime(KEY))
        }

    @Test
    fun `a key lives as long as the use of a limit the call does not name`() =
        runBlocking {
            limiter.charge(TEAM, TEN_TOKENS, TokenCount(25))
            limiter.admit(TEAM, FIVE_REQUESTS)
            assertExpiresIn(150.seconds + 1.seconds)

            script.run(KEY, FIVE_REQUESTS, BucketStep(addRequests = -1))
            assertExpiresIn(150.seconds + 1.seconds)

            val before = TestRedis.commands.hgetall(KEY)
            script.run(KEY, TeamLimits.NONE, BucketStep())
            assertEquals(before, TestRedis.commands.hgetall(KEY))
            assertExpiresIn(150.seconds + 1.seconds)
        }

    // Lettuce's thread serves every call of the process (ADR-RL-01-004).
    @Test
    @Suppress("InjectDispatcher")
    fun `a decision goes on off the thread that reads Redis`() {
        val threads =
            runBlocking(Dispatchers.Unconfined) {
                List(50) {
                    withContext(Dispatchers.Default) {
                        withContext(Dispatchers.Unconfined) {
                            limiter.admit(TEAM, BOTH)
                            Thread.currentThread().name
                        }
                    }
                }
            }

        assertTrue(threads.none { it.startsWith("lettuce") }) { "$threads" }
        assertTrue(threads.any { it.startsWith("parallel-") }) { "$threads" }
    }

    @Test
    fun `a key RL-02 adds for a team falls in the slot of its bucket`() {
        assertEquals(SlotHash.getSlot(KEY), SlotHash.getSlot("$KEY:hold:01890a5d-ac96-774b-bcce-b302099a8057:0"))
    }

    @Test
    fun `a lost script cache changes no result`() =
        runBlocking {
            assertTrue(limiter.admit(TEAM, FIVE_REQUESTS) is Admission.Admitted)
            TestRedis.commands.scriptFlush()

            val next = limiter.admit(TEAM, FIVE_REQUESTS) as Admission.Admitted

            assertEquals(3L, next.requests?.remaining)
        }

    @Test
    fun `the counts say what was decided`() =
        runBlocking {
            repeat(6) { limiter.admit(TEAM, FIVE_REQUESTS) }

            val stats = limiter.stats()

            assertEquals(5L, stats.allowed)
            assertEquals(mapOf(LimitKind.REQUESTS to 1L, LimitKind.TOKENS to 0L), stats.refused)
            assertEquals(0L, stats.unchecked.values.sum())
        }

    // RL-01 claim U10: 137 bytes on Redis 8.10.
    @Test
    fun `a bucket is small`() =
        runBlocking {
            limiter.admit(TEAM, BOTH)
            limiter.charge(TEAM, BOTH, TokenCount(5))

            val bytes = checkNotNull(TestRedis.commands.memoryUsage(KEY))

            assertTrue(bytes <= 200) { "$bytes" }
        }

    @Test
    fun `a warm-up leaves no key`() =
        runBlocking {
            assertTrue(limiter.warmUp())

            assertEquals(emptyList<String>(), TestRedis.commands.keys("llmgw:rl:{warm-up}*"))
        }

    private companion object {
        val KEY = "llmgw:rl:{$TEAM}"
        val CONNECTION = TestRedis.opened()
    }
}
