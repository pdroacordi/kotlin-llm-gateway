package io.github.pdroacordi.llmgateway.gateway.core.ratelimit

import io.github.pdroacordi.llmgateway.gateway.core.chat.TokenCount
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import kotlin.time.Duration
import kotlin.time.Duration.Companion.ZERO
import kotlin.time.TestTimeSource

class InMemoryRateLimiterTest : RateLimiterContract() {
    private val time = TestTimeSource()
    private val fake = InMemoryRateLimiter(time)

    override val slack: Duration = ZERO

    override fun limiter(): RateLimiterPort = fake

    override suspend fun advance(duration: Duration) {
        time += duration
    }

    override suspend fun reserve(
        limits: TeamLimits,
        tokens: Long,
    ): Admission = fake.reserve(TEAM, limits, tokens)

    override suspend fun settle(
        limits: TeamLimits,
        difference: Long,
    ) {
        fake.settle(TEAM, limits, difference)
    }

    @Test
    fun `an outage is unchecked and charges nothing`() =
        runTest {
            fake.available = false

            assertEquals(Admission.Unchecked, fake.admit(TEAM, BOTH))
            assertFalse(fake.charge(TEAM, BOTH, TokenCount(1)))

            assertEquals(emptyList<InMemoryRateLimiter.Charge>(), fake.charges)
        }
}
