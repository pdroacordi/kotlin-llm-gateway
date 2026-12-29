package io.github.pdroacordi.llmgateway.gateway.infra.redis

import io.github.pdroacordi.llmgateway.gateway.core.cache.CacheRead
import io.github.pdroacordi.llmgateway.gateway.core.cache.CacheTtl
import io.github.pdroacordi.llmgateway.gateway.core.cache.ResponseCacheContract
import io.github.pdroacordi.llmgateway.gateway.core.cache.ResponseCachePort
import io.github.pdroacordi.llmgateway.gateway.core.error.ResponseCacheUnavailable
import io.github.pdroacordi.llmgateway.gateway.core.ratelimit.RequestsPerMinute
import io.github.pdroacordi.llmgateway.gateway.core.ratelimit.TeamLimits
import io.github.pdroacordi.llmgateway.gateway.core.team.StoreResult
import io.github.pdroacordi.llmgateway.gateway.core.team.TeamId
import io.lettuce.core.cluster.SlotHash
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

class RedisResponseCacheIntegrationTest : ResponseCacheContract() {
    private val cache = RedisResponseCache(CONNECTION, TestRedis.PATIENT)

    override fun cache(): ResponseCachePort = cache

    override suspend fun advance(duration: Duration) = delay(duration)

    @Test
    fun `the key is versioned, holds the team as its hash tag and lives as long as asked`() =
        runBlocking {
            val key = key(team, "a")
            cache.store(key, ONE, CacheTtl(600))

            val name = "llmgw:cache:v1:{$team}:${key.digest}"
            assertEquals(listOf(name), TestRedis.commands.keys("llmgw:cache:*{$team}*"))
            assertTrue(TestRedis.commands.pttl(name) in 590_000L..600_000L)
            assertEquals(SlotHash.getSlot("llmgw:rl:{$team}"), SlotHash.getSlot(name))
        }

    @Test
    fun `an entry of 1 MB comes back whole`() =
        runBlocking {
            val large = Random.nextBytes(1024 * 1024)

            assertTrue(cache.store(key(team, "a"), large, HOUR))

            assertArrayEquals(large, cache.find(key(team, "a")).bytes())
        }

    @Test
    fun `deleteAll finds a team's entries of every version among many keys, and nothing else`() =
        runBlocking {
            val others = (1..20).map { Uuid.random() }
            (0 until 20_000).chunked(1000).forEach { numbers ->
                TestRedis.commands.mset(numbers.associate { "llmgw:cache:v1:{${others[it % 20]}}:$it" to "x" })
            }
            // More than one page of SCAN.
            TestRedis.commands.mset((0 until 2_500).associate { "llmgw:cache:v1:{$team}:$it" to "x" })
            TestRedis.commands.set("llmgw:cache:v0:{$team}:old", "x")
            val limiter = RedisRateLimiter(TEXT, TestRedis.PATIENT)
            limiter.admit(team, TeamLimits(RequestsPerMinute(1), null))

            assertEquals(StoreResult.Ok(2_501L), cache.deleteAll(team))

            assertEquals(listOf("llmgw:rl:{$team}"), TestRedis.commands.keys("*$team*"))
            assertEquals(20_000, others.sumOf { TestRedis.commands.keys("llmgw:cache:v1:{$it}:*").size })
            others.forEach { cache.deleteAll(TeamId(it)) }
        }

    // With 4 s a command, 30 s are over after seven of the at least ten that 10 000 keys take.
    @Test
    fun `the 30 seconds of a delete are for all of its commands together`() =
        runBlocking {
            TestRedis.commands.mset((0 until 10_000).associate { "llmgw:cache:v1:{$team}:$it" to "x" })
            val slow = RedisResponseCache(CONNECTION, TestRedis.PATIENT, SteppingTime(4.seconds))

            assertEquals(StoreResult.Failed(ResponseCacheUnavailable), slow.deleteAll(team))

            val left = TestRedis.commands.keys("llmgw:cache:v1:{$team}:*").size
            assertTrue(left in 1..9_999) { "$left left" }
            assertEquals(StoreResult.Ok(left.toLong()), cache.deleteAll(team))
        }

    // Lettuce's thread serves every lookup of the process.
    @Test
    @Suppress("InjectDispatcher")
    fun `a lookup goes on off the thread that reads Redis`() {
        val threads =
            runBlocking(Dispatchers.Unconfined) {
                List(50) {
                    withContext(Dispatchers.Default) {
                        withContext(Dispatchers.Unconfined) {
                            cache.find(key(team, "a"))
                            Thread.currentThread().name
                        }
                    }
                }
            }

        assertTrue(threads.none { it.startsWith("lettuce") }) { "$threads" }
        assertTrue(threads.any { it.startsWith("parallel-") }) { "$threads" }
    }

    @Test
    fun `a warm-up leaves no key`() =
        runBlocking {
            assertTrue(cache.warmUp())

            assertEquals(emptyList<String>(), TestRedis.commands.keys("llmgw:cache:*warm-up*"))
        }

    // CACHE-01 claim U1.
    @Test
    fun `the cache's connection and the limiter's are two`() =
        runBlocking {
            val limiter = RedisRateLimiter(TEXT, TestRedis.PATIENT)
            limiter.warmUp()
            cache.warmUp()

            val reading = clientsUsedBy { cache.find(key(team, "a")) }
            val limiting = clientsUsedBy { limiter.admit(team, TeamLimits(RequestsPerMinute(1), null)) }

            assertEquals(1, reading.size) { "$reading" }
            assertEquals(1, limiting.size) { "$limiting" }
            assertNotEquals(reading, limiting)
        }

    /** The IDs of the clients that sent a command during [block]; other suites leave idle ones on this Redis. */
    private suspend fun clientsUsedBy(block: suspend () -> Unit): Set<String> {
        val before = commandsByClient()
        block()
        return commandsByClient().filter { (id, commands) -> before[id] != commands }.keys
    }

    /** Without the client that asks. */
    private fun commandsByClient(): Map<String, String> =
        TestRedis.commands
            .clientList()
            .lines()
            .filter { it.isNotBlank() && "cmd=client|list" !in it }
            .associate { it.member("id") to it.member("tot-cmds") }

    private fun String.member(name: String): String = split(' ').first { it.startsWith("$name=") }.substringAfter('=')

    private companion object {
        val CONNECTION = TestRedis.bytes().also { runBlocking { it.open() } }
        val TEXT = TestRedis.opened()
    }
}
