package io.github.pdroacordi.llmgateway.gateway.infra.redis

import io.github.pdroacordi.llmgateway.gateway.core.chat.TokenCount
import io.github.pdroacordi.llmgateway.gateway.core.ratelimit.Admission
import io.github.pdroacordi.llmgateway.gateway.core.ratelimit.RequestsPerMinute
import io.github.pdroacordi.llmgateway.gateway.core.ratelimit.TeamLimits
import io.github.pdroacordi.llmgateway.gateway.core.ratelimit.TokensPerMinute
import io.github.pdroacordi.llmgateway.gateway.core.team.TeamId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource
import kotlin.uuid.Uuid

/** Two limiters with a connection each, as two gateways have. */
@Suppress("InjectDispatcher")
class RedisRateLimiterConcurrencyTest {
    private val connections = List(2) { TestRedis.opened() }
    private val limiters = connections.map { RedisRateLimiter(it, TestRedis.PATIENT) }
    private val team = TeamId(Uuid.random())

    @AfterEach
    fun close() {
        connections.forEach { it.close() }
    }

    private fun <T> CoroutineScope.each(call: suspend (RedisRateLimiter) -> T): List<Deferred<T>> =
        List(CALLS) { async(Dispatchers.Default) { call(limiters[it % 2]) } }

    @Test
    fun `callers that ask together get no more than the limit`() =
        runBlocking {
            val limits = TeamLimits(RequestsPerMinute(100), null)
            val start = TimeSource.Monotonic.markNow()

            val admissions = each { it.admit(team, limits) }.awaitAll()

            // One more comes back every 0.6 s.
            val most = 100 + (start.elapsedNow() / 600.milliseconds).toInt()
            val passed = admissions.count { it is Admission.Admitted }
            assertTrue(passed in 100..most) { "$passed of $CALLS passed, at most $most allowed" }
            assertEquals(CALLS - passed, admissions.count { it is Admission.Refused })
        }

    @Test
    fun `no charge is lost among many`() =
        runBlocking {
            // One token drains in 0.6 s, and the cap is 600.
            val limits = TeamLimits(null, TokensPerMinute(100))
            val start = TimeSource.Monotonic.markNow()

            val applied = each { it.charge(team, limits, TokenCount(1)) }.awaitAll()
            val refused = limiters.last().admit(team, limits) as Admission.Refused

            assertTrue(applied.all { it })
            val inUse = checkNotNull(refused.tokens).resetsIn
            val charged = (CALLS * 600).milliseconds
            assertTrue(inUse in charged - start.elapsedNow()..charged + 1.milliseconds) { "$inUse of $charged" }
        }

    private companion object {
        const val CALLS = 400
    }
}
