package io.github.pdroacordi.llmgateway.gateway.infra.redis

import io.github.pdroacordi.llmgateway.gateway.core.ratelimit.Admission
import io.github.pdroacordi.llmgateway.gateway.core.ratelimit.RequestsPerMinute
import io.github.pdroacordi.llmgateway.gateway.core.ratelimit.TeamLimits
import io.github.pdroacordi.llmgateway.gateway.core.team.TeamId
import io.lettuce.core.KillArgs
import kotlinx.coroutines.reactor.asCoroutineDispatcher
import kotlinx.coroutines.reactor.mono
import kotlinx.coroutines.runBlocking
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import reactor.core.publisher.Flux
import reactor.core.scheduler.Schedulers
import java.time.Duration
import java.util.concurrent.TimeUnit
import kotlin.uuid.Uuid

/** Threads that must not block meet at one connection (RL-01 claim U3). BlockHound watches Lettuce's threads too. */
class RedisBlockHoundIntegrationTest {
    private val scheduler = Schedulers.newParallel("rate-limited", THREADS)
    private val connection = TestRedis.connection()
    private val limiter = RedisRateLimiter(connection, TestRedis.PATIENT)
    private val team = TeamId(Uuid.random())

    @AfterEach
    fun close() {
        scheduler.dispose()
        connection.close()
    }

    @Test
    fun `the connect and the first call pass`() {
        val admission =
            mono(scheduler.asCoroutineDispatcher()) {
                check(limiter.warmUp())
                limiter.admit(team, LIMITS)
            }.block(Duration.ofSeconds(20))

        assertTrue(admission is Admission.Admitted) { "$admission" }
        assertEquals(
            0L,
            limiter
                .stats()
                .unchecked.values
                .sum(),
        )
    }

    @Test
    fun `connections cut under load are made again, and no caller hangs`() {
        val loads =
            Flux
                .range(0, THREADS)
                .flatMap({
                    mono(scheduler.asCoroutineDispatcher()) {
                        check(limiter.warmUp())
                        repeat(CALLS / THREADS) { limiter.admit(team, LIMITS) }
                    }
                }, THREADS)
                .then()
                .toFuture()
        repeat(20) {
            Thread.sleep(50)
            TestRedis.commands.clientKill(KillArgs.Builder.typeNormal().skipme())
        }

        loads.get(1, TimeUnit.MINUTES)

        await().atMost(Duration.ofSeconds(2)).until {
            mono(scheduler.asCoroutineDispatcher()) { limiter.admit(team, LIMITS) }.block() is Admission.Admitted
        }
        val unchecked = limiter.stats().unchecked
        assertEquals(0L, unchecked.getValue(FailureCause.BUG)) { "$unchecked" }
        assertTrue(unchecked.getValue(FailureCause.UNREACHABLE) > 0) { "$unchecked" }
    }

    @Test
    fun `callers on many threads never block at the shared connection`() {
        val admissions =
            Flux
                .range(0, THREADS)
                .flatMap({
                    mono(scheduler.asCoroutineDispatcher()) {
                        check(limiter.warmUp())
                        List(CALLS / THREADS) { limiter.admit(team, LIMITS) }.count { it is Admission.Admitted }
                    }
                }, THREADS)
                .collectList()
                .block(Duration.ofMinutes(1))
                .orEmpty()

        assertEquals(CALLS, admissions.sum()) { "${limiter.stats()}" }
    }

    private companion object {
        /** The app's warm-up loads these classes on its startup thread, which may block. */
        @JvmStatic
        @BeforeAll
        fun loadClasses() {
            TestRedis.connection().use { runBlocking { check(RedisRateLimiter(it, TestRedis.PATIENT).warmUp()) } }
        }

        const val THREADS = 32
        const val CALLS = 20_000
        val LIMITS = TeamLimits(RequestsPerMinute(RequestsPerMinute.MAX), null)
    }
}
