package io.github.pdroacordi.llmgateway.gateway.infra.redis

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.github.dockerjava.api.DockerClient
import io.github.pdroacordi.llmgateway.gateway.core.cache.CacheKey
import io.github.pdroacordi.llmgateway.gateway.core.cache.CacheRead
import io.github.pdroacordi.llmgateway.gateway.core.cache.CacheTtl
import io.github.pdroacordi.llmgateway.gateway.core.chat.TokenCount
import io.github.pdroacordi.llmgateway.gateway.core.error.ResponseCacheUnavailable
import io.github.pdroacordi.llmgateway.gateway.core.ratelimit.Admission
import io.github.pdroacordi.llmgateway.gateway.core.ratelimit.RequestsPerMinute
import io.github.pdroacordi.llmgateway.gateway.core.ratelimit.TeamLimits
import io.github.pdroacordi.llmgateway.gateway.core.ratelimit.TokensPerMinute
import io.github.pdroacordi.llmgateway.gateway.core.team.StoreResult
import io.github.pdroacordi.llmgateway.gateway.core.team.TeamId
import io.github.pdroacordi.llmgateway.testsupport.StackImages
import io.lettuce.core.api.sync.RedisCommands
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.slf4j.LoggerFactory
import org.testcontainers.DockerClientFactory
import org.testcontainers.containers.GenericContainer
import java.net.ServerSocket
import java.time.Duration
import kotlin.random.Random
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlin.time.measureTime
import kotlin.time.measureTimedValue
import kotlin.uuid.Uuid

/** A private container, because these tests pause, stop and fill it. Its host port is fixed, so a restart keeps it. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RedisResponseCacheFailureIntegrationTest {
    private class RedisContainer : GenericContainer<RedisContainer>(StackImages.REDIS)

    private val docker: DockerClient = DockerClientFactory.instance().client()
    private val port = ServerSocket(0).use { it.localPort }
    private val container = RedisContainer().withExposedPorts(REDIS_PORT)
    private val uri get() = "redis://${container.host}:$port"
    private var team = TeamId(Uuid.random())
    private val logger = LoggerFactory.getLogger(RedisResponseCache::class.java) as Logger
    private val lines = ListAppender<ILoggingEvent>()
    private val opened = mutableListOf<AutoCloseable>()

    @BeforeAll
    fun start() {
        container.portBindings = listOf("127.0.0.1:$port:$REDIS_PORT")
        container.start()
    }

    @AfterAll
    fun stop() {
        container.stop()
    }

    @BeforeEach
    fun listen() {
        team = TeamId(Uuid.random())
        lines.list.clear()
        lines.start()
        logger.addAppender(lines)
    }

    @AfterEach
    fun close() {
        logger.detachAppender(lines)
        opened.forEach { it.close() }
        opened.clear()
    }

    private fun warmed(
        uri: String = this.uri,
        timeout: kotlin.time.Duration = TIMEOUT,
    ): RedisResponseCache {
        val connection = TestRedis.bytes(uri, 2.seconds).also { opened += it }
        // The first exchange loads classes, which can take longer than a lookup may.
        await().until { runBlocking { RedisResponseCache(connection, timeout).warmUp() } }
        return RedisResponseCache(connection, timeout)
    }

    private fun key(name: String = "a") = CacheKey(team, name)

    private fun RedisResponseCache.look(name: String = "a"): CacheRead = runBlocking { find(key(name)) }

    private fun RedisResponseCache.put(
        name: String = "a",
        bytes: ByteArray = BYTES,
    ): Boolean = runBlocking { store(key(name), bytes, HOUR) }

    private fun messages(level: Level): List<String> =
        lines.list.filter { it.level == level }.map { it.formattedMessage }

    private fun paused(block: () -> Unit) {
        docker.pauseContainerCmd(container.containerId).exec()
        try {
            block()
        } finally {
            docker.unpauseContainerCmd(container.containerId).exec()
        }
    }

    @Test
    fun `a hung Redis costs a lookup the timeout and a store one second, and answers again afterwards`() {
        val cache = warmed()
        assertTrue(cache.put())
        paused {
            repeat(10) {
                val (read, took) = measureTimedValue { cache.look() }
                assertEquals(CacheRead.Unavailable, read)
                assertTrue(took < TIMEOUT + MARGIN) { "took $took" }
            }
            val (stored, took) = measureTimedValue { cache.put("b") }
            assertFalse(stored)
            assertTrue(took in 900.milliseconds..1.seconds + MARGIN) { "took $took" }
        }

        await().atMost(Duration.ofSeconds(2)).until { cache.look() is CacheRead.Found }
        assertEquals(
            listOf("Response cache not answering: cause=TimeoutException lookups=1 writesNotConfirmed=0"),
            messages(Level.WARN),
        )
        assertEquals(1, messages(Level.INFO).size)
        assertTrue(messages(Level.INFO).single().endsWith("writesNotConfirmed=1")) { "${messages(Level.INFO)}" }
        // Why the count does not say "lost": Redis read the command when it woke up.
        assertTrue(cache.look("b") is CacheRead.Found)
    }

    @Test
    fun `a stopped Redis costs nothing, and a restarted one takes entries again`() {
        val cache = warmed()
        cache.put()
        docker.stopContainerCmd(container.containerId).withTimeout(1).exec()
        try {
            await().until { cache.look() == CacheRead.Unavailable }
            val took =
                measureTime {
                    repeat(100) {
                        assertEquals(CacheRead.Unavailable, cache.look())
                        assertFalse(cache.put())
                    }
                }
            assertTrue(took < 1.seconds) { "200 calls took $took" }
            assertEquals(StoreResult.Failed(ResponseCacheUnavailable), runBlocking { cache.deleteAll(team) })
        } finally {
            docker.startContainerCmd(container.containerId).exec()
        }

        await().atMost(Duration.ofSeconds(3)).until { cache.look() != CacheRead.Unavailable }
        assertTrue(cache.put("new"))
        assertArrayEquals(BYTES, (cache.look("new") as CacheRead.Found).bytes)
        val warnings = messages(Level.WARN)
        assertEquals(1, warnings.count { it.startsWith("Response cache not answering") }) { "$warnings" }
        assertEquals(1, warnings.count { it.startsWith("Team cache not fully deleted: team=$team") }) { "$warnings" }
        assertTrue(lines.list.none { "$port" in it.formattedMessage || it.throwableProxy != null }) { "${lines.list}" }
    }

    @Test
    fun `under traffic a Redis that vanishes is left for a new connection within seconds`() {
        CuttingProxy(container.host, port).use { proxy ->
            val cache = warmed(proxy.uri)
            val before = proxy.connections

            proxy.swallow()
            await().atMost(Duration.ofSeconds(8)).pollInterval(Duration.ofMillis(20)).until {
                cache.look() == CacheRead.Absent
            }

            assertEquals(before + 1, proxy.connections)
        }
    }

    @Test
    fun `the limiter still decides while the cache's connection is silent, and keeps its own`() {
        CuttingProxy(container.host, port).use { proxy ->
            val cache = warmed(proxy.uri)
            val limiter = RedisRateLimiter(TestRedis.opened(uri).also { opened += it }, 1.seconds)
            val limits = TeamLimits(RequestsPerMinute(RequestsPerMinute.MAX), null)

            proxy.swallow()
            // Past the 5 s after which a silent connection is dropped.
            await().atMost(Duration.ofSeconds(8)).pollInterval(Duration.ofMillis(20)).until {
                val admission = runBlocking { limiter.admit(team, limits) }
                assertTrue(admission is Admission.Admitted) { "$admission" }
                cache.look() == CacheRead.Absent
            }
        }
    }

    @Test
    fun `a caller that leaves during a lookup is cancelled and not counted`() {
        val cache = warmed(timeout = 5.seconds)
        paused {
            runBlocking {
                val call = launch { cache.find(key()) }
                delay(200.milliseconds)
                val took = measureTime { call.cancelAndJoin() }
                assertTrue(took < 1.seconds) { "took $took" }
            }
        }

        assertEquals(emptyList<ILoggingEvent>(), lines.list)
    }

    private fun limitedTo(
        policy: String,
        block: (RedisCommands<String, String>) -> Unit,
    ) {
        TestRedis.connect(uri).use { plain ->
            val redis = plain.sync()
            redis.flushall()
            redis.configSet("maxmemory", "$MAX_MEMORY")
            redis.configSet("maxmemory-policy", policy)
            try {
                block(redis)
            } finally {
                redis.configSet("maxmemory", "0")
                redis.configSet("maxmemory-policy", "noeviction")
                redis.flushall()
            }
        }
    }

    @Test
    fun `a full Redis that does not evict refuses the store, and reads go on`() {
        val cache = warmed()
        limitedTo("noeviction") { _ ->
            assertTrue(cache.put("kept"))
            val stored = (1..200).count { cache.put("$it", Random.nextBytes(100_000)) }

            assertTrue(stored in 1..199) { "$stored of 200" }
            assertFalse(cache.put("one more", Random.nextBytes(100_000)))
            assertTrue(cache.look("kept") is CacheRead.Found)
        }
        assertEquals(0, messages(Level.ERROR).size)
    }

    @Test
    fun `while a full Redis refuses writes, no read is reported as the recovery`() {
        val cache = warmed()
        limitedTo("noeviction") { redis ->
            assertTrue(cache.put("kept"))
            // Below what it uses, so it refuses every write.
            redis.configSet("maxmemory", "1")

            repeat(3) {
                assertFalse(cache.put())
                assertTrue(cache.look("kept") is CacheRead.Found)
            }

            assertEquals(1, messages(Level.WARN).size)
            assertEquals(emptyList<String>(), messages(Level.INFO))
        }
        assertTrue(cache.put())
        assertEquals(
            listOf("Response cache answering again: lookups=0 writesNotConfirmed=2"),
            messages(Level.INFO),
        )
    }

    @Test
    fun `a command of a delete gets only what is left of its 30 seconds`() {
        val connection = TestRedis.bytes(uri, 2.seconds).also { opened += it }
        assertTrue(runBlocking { RedisResponseCache(connection, 2.seconds).warmUp() })
        val cache = RedisResponseCache(connection, TIMEOUT, SteppingTime(29.5.seconds))
        paused {
            val (result, took) = measureTimedValue { runBlocking { cache.deleteAll(team) } }

            assertEquals(StoreResult.Failed(ResponseCacheUnavailable), result)
            assertTrue(took in 400.milliseconds..500.milliseconds + MARGIN) { "took $took" }
        }
    }

    // CACHE-01 claim U8. Redis's LRU clock counts seconds, so a bucket in use is told from an entry only when the cache
    // takes more than a second or two to turn over the whole memory: hence the pace.
    @Test
    fun `a bucket in use survives a cache that turns over all of the memory every three seconds`() {
        val cache = warmed()
        val limiter = RedisRateLimiter(TestRedis.opened(uri).also { opened += it }, 1.seconds)
        val limits = TeamLimits(null, TokensPerMinute(USED))
        limitedTo("allkeys-lru") { _ ->
            // In use for a minute, so an evicted bucket shows: it starts again with every token left.
            runBlocking { limiter.charge(team, limits, TokenCount(USED)) }
            val start = TimeSource.Monotonic.markNow()
            repeat(TURNS * ENTRIES) { entry ->
                val early = TURN * entry / ENTRIES - start.elapsedNow()
                if (early.isPositive()) runBlocking { delay(early) }
                assertTrue(cache.put("$entry", Random.nextBytes(ENTRY_BYTES)))
                val tokens = checkNotNull(runBlocking { limiter.admit(team, limits) as Admission.Admitted }.tokens)
                assertTrue(tokens.remaining < USED) { "evicted at entry $entry: $tokens" }
            }

            assertEquals(CacheRead.Absent, cache.look("0"))
        }
    }

    private companion object {
        const val REDIS_PORT = 6379
        const val USED = 1_000_000_000L
        const val MAX_MEMORY = 10L * 1024 * 1024
        const val ENTRY_BYTES = 8 * 1024
        const val ENTRIES = (MAX_MEMORY / ENTRY_BYTES).toInt()
        const val TURNS = 5
        val TURN = 3.seconds
        val HOUR = CacheTtl(3600)
        val BYTES = "a stored reply".encodeToByteArray()
        val TIMEOUT = 50.milliseconds
        val MARGIN = 400.milliseconds
    }
}
