package io.github.pdroacordi.llmgateway.gateway.infra.redis

import io.github.pdroacordi.llmgateway.gateway.core.cache.CacheKey
import io.github.pdroacordi.llmgateway.gateway.core.cache.CacheRead
import io.github.pdroacordi.llmgateway.gateway.core.cache.CacheTtl
import io.github.pdroacordi.llmgateway.gateway.core.team.TeamId
import kotlinx.coroutines.reactor.asCoroutineDispatcher
import kotlinx.coroutines.reactor.mono
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import reactor.core.publisher.Flux
import reactor.core.scheduler.Schedulers
import java.time.Duration
import kotlin.uuid.Uuid

/** As `RedisBlockHoundIntegrationTest`, with values of every size up to the largest entry. */
class RedisCacheBlockHoundIntegrationTest {
    private val scheduler = Schedulers.newParallel("cached", THREADS)
    private val connection = TestRedis.bytes()
    private val cache = RedisResponseCache(connection, TestRedis.PATIENT)
    private val team = TeamId(Uuid.random())

    @AfterEach
    fun close() {
        runBlocking { cache.deleteAll(team) }
        scheduler.dispose()
        connection.close()
    }

    private suspend fun work(caller: Int): Int {
        check(cache.warmUp())
        var found = 0
        repeat(STEPS / THREADS) { step ->
            val key = CacheKey(team, "$caller-${step % 8}")
            check(cache.store(key, ByteArray(SIZES[step % SIZES.size]), CacheTtl(60)))
            if (cache.find(key) is CacheRead.Found) found += 1
        }
        return found
    }

    @Test
    fun `callers on many threads never block at the shared connection`() {
        val found =
            Flux
                .range(0, THREADS)
                .flatMap({ caller -> mono(scheduler.asCoroutineDispatcher()) { work(caller) } }, THREADS)
                .collectList()
                .block(Duration.ofMinutes(2))
                .orEmpty()

        assertEquals(STEPS, found.sum())
    }

    private companion object {
        /** The app's warm-up loads these classes on its startup thread, which may block. */
        @JvmStatic
        @BeforeAll
        fun loadClasses() {
            TestRedis.bytes().use { runBlocking { check(RedisResponseCache(it, TestRedis.PATIENT).warmUp()) } }
        }

        const val THREADS = 32

        /** Each is a store and a find: 20 000 commands. */
        const val STEPS = 10_016 - 10_016 % THREADS
        val SIZES = listOf(10, 2_000, 30_000, 256 * 1024)
    }
}
