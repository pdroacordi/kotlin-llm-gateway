package io.github.pdroacordi.llmgateway.gateway.infra.redis

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.AppenderBase
import ch.qos.logback.core.read.ListAppender
import com.github.dockerjava.api.DockerClient
import io.github.pdroacordi.llmgateway.gateway.core.chat.TokenCount
import io.github.pdroacordi.llmgateway.gateway.core.ratelimit.Admission
import io.github.pdroacordi.llmgateway.gateway.core.ratelimit.RequestsPerMinute
import io.github.pdroacordi.llmgateway.gateway.core.ratelimit.TeamLimits
import io.github.pdroacordi.llmgateway.gateway.core.ratelimit.TokensPerMinute
import io.github.pdroacordi.llmgateway.gateway.core.team.TeamId
import io.github.pdroacordi.llmgateway.testsupport.StackImages
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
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
import java.util.Collections
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlin.time.measureTime
import kotlin.time.measureTimedValue
import kotlin.uuid.Uuid

/** A private container, because these tests pause and stop it. Its host port is fixed, so a restart keeps it. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RedisRateLimiterFailureIntegrationTest {
    private class RedisContainer : GenericContainer<RedisContainer>(StackImages.REDIS)

    private val docker: DockerClient = DockerClientFactory.instance().client()
    private val port = ServerSocket(0).use { it.localPort }
    private val container = RedisContainer().withExposedPorts(REDIS_PORT)
    private val uri get() = "redis://${container.host}:$port"
    private var team = TeamId(Uuid.random())
    private val logger = LoggerFactory.getLogger(RedisRateLimiter::class.java) as Logger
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
        // A step of an earlier test can still be applied, after its Redis came back.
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

    private fun limiter(
        uri: String = this.uri,
        timeout: kotlin.time.Duration = TIMEOUT,
    ): RedisRateLimiter {
        val connection = TestRedis.connection(uri, 2.seconds).also { opened += it }
        return RedisRateLimiter(connection, timeout)
    }

    private fun warmed(
        uri: String = this.uri,
        timeout: kotlin.time.Duration = TIMEOUT,
    ): RedisRateLimiter =
        limiter(uri, timeout).also { limiter ->
            runBlocking { assertTrue(limiter.warmUp()) }
            // A first decision loads the script and the classes.
            await().until { runBlocking { limiter.admit(TeamId(Uuid.random()), LIMITS) is Admission.Admitted } }
        }

    private fun RedisRateLimiter.ask(): Admission = runBlocking { admit(team, LIMITS) }

    /** From INFO, of every logger but Lettuce's, which the app turns off. */
    private fun everythingLogged(block: () -> Unit): List<ILoggingEvent> {
        val root = LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME) as Logger
        val all = Collections.synchronizedList(mutableListOf<ILoggingEvent>())
        val appender =
            object : AppenderBase<ILoggingEvent>() {
                override fun append(event: ILoggingEvent) {
                    if (event.level.isGreaterOrEqual(Level.INFO) &&
                        !event.loggerName.startsWith("io.lettuce")
                    ) {
                        all += event
                    }
                }
            }
        appender.start()
        root.addAppender(appender)
        try {
            block()
        } finally {
            root.detachAppender(appender)
        }
        return all.toList()
    }

    private fun count(level: Level): Int = lines.list.count { it.level == level }

    @Test
    fun `a hung Redis costs a call the timeout, and answers again afterwards`() {
        val limiter = warmed()
        docker.pauseContainerCmd(container.containerId).exec()
        try {
            repeat(10) {
                val (admission, took) = measureTimedValue { limiter.ask() }
                assertEquals(Admission.Unchecked, admission)
                assertTrue(took < TIMEOUT + MARGIN) { "took $took" }
            }
            assertFalse(runBlocking { limiter.charge(team, LIMITS, TokenCount(5)) })
        } finally {
            docker.unpauseContainerCmd(container.containerId).exec()
        }

        await().atMost(Duration.ofSeconds(2)).until { limiter.ask() is Admission.Admitted }
        val stats = limiter.stats()
        assertTrue(stats.unchecked.getValue(FailureCause.TIMEOUT) >= 10) { "$stats" }
        assertEquals(1L, stats.chargesFailed)
        assertEquals(1, count(Level.WARN)) { lines.list.toString() }
        assertEquals(1, count(Level.INFO)) { lines.list.toString() }
    }

    @Test
    fun `a stopped Redis costs a call nothing, and a restarted one is asked again within two seconds`() {
        val limiter = warmed()
        docker.stopContainerCmd(container.containerId).withTimeout(1).exec()
        try {
            await().until { limiter.ask() == Admission.Unchecked }
            val took = measureTime { repeat(100) { assertEquals(Admission.Unchecked, limiter.ask()) } }
            assertTrue(took < 1.seconds) { "100 calls took $took" }
        } finally {
            docker.startContainerCmd(container.containerId).exec()
        }

        await()
            .atMost(Duration.ofSeconds(2))
            .pollInterval(Duration.ofMillis(50))
            .until { limiter.ask() is Admission.Admitted }
        assertTrue(limiter.stats().unchecked.getValue(FailureCause.UNREACHABLE) >= 100) { "${limiter.stats()}" }
        assertEquals(1, count(Level.WARN)) { lines.list.toString() }
        assertEquals(1, count(Level.INFO)) { lines.list.toString() }
    }

    @Test
    fun `with no Redis at the start the warm-up ends in time, calls are unchecked, and a later one connects`() {
        val free = ServerSocket(0).use { it.localPort }
        val limiter = limiter("redis://127.0.0.1:$free")
        val (connected, took) = measureTimedValue { runBlocking { limiter.warmUp() } }
        assertFalse(connected)
        assertTrue(took < 2.seconds + MARGIN) { "took $took" }
        assertEquals(Admission.Unchecked, limiter.ask())

        CuttingProxy(container.host, port, free).use {
            await().atMost(Duration.ofSeconds(5)).until { runBlocking { limiter.warmUp() } }
            assertTrue(limiter.ask() is Admission.Admitted)
        }
        assertEquals(1, count(Level.WARN)) { lines.list.toString() }
    }

    // RL-01 claim U2.
    @Test
    fun `a charge whose connection is cut before the reply is applied once and never sent again`() {
        CuttingProxy(container.host, port).use { proxy ->
            val limiter = warmed(proxy.uri, 2.seconds)
            val before = proxy.connections

            proxy.cutNextReply = true
            assertFalse(runBlocking { limiter.charge(team, LIMITS, TokenCount(CHARGE)) })
            assertEquals(1, proxy.repliesCut)

            await().atMost(Duration.ofSeconds(5)).until { limiter.ask() is Admission.Admitted }
            assertTrue(proxy.connections > before)
            // A resend would come with the reconnect; the later calls passed on the same connection after it.
            val tokens = checkNotNull((limiter.ask() as Admission.Admitted).tokens)
            assertTrue(tokens.limit - tokens.remaining in CHARGE - DRAINED..CHARGE) { "$tokens" }
        }
    }

    @Test
    fun `under traffic a Redis that vanishes is left for a new connection within seconds`() {
        CuttingProxy(container.host, port).use { proxy ->
            val limiter = warmed(proxy.uri)
            val before = proxy.connections

            proxy.swallow()
            val slowest = AtomicReference(kotlin.time.Duration.ZERO)
            await().atMost(Duration.ofSeconds(8)).pollInterval(Duration.ofMillis(20)).until {
                val (admission, took) = measureTimedValue { limiter.ask() }
                slowest.updateAndGet { maxOf(it, took) }
                admission is Admission.Admitted
            }

            assertEquals(before + 1, proxy.connections)
            assertTrue(slowest.get() < TIMEOUT + MARGIN) { "a call took $slowest" }
        }
    }

    // docs/knowledge/gotchas/mono-from-future-logs-a-failure-after-the-deadline.md
    @Test
    fun `commands that still wait when a dead connection is dropped log nothing`() {
        CuttingProxy(container.host, port).use { proxy ->
            val limiter = warmed(proxy.uri)
            val logged =
                everythingLogged {
                    proxy.swallow()
                    runBlocking {
                        // 100 calls at a time, each as long as the deadline: about 1000 a second until after the drop.
                        val start = TimeSource.Monotonic.markNow()
                        while (start.elapsedNow() <
                            7.seconds
                        ) {
                            List(100) { async { limiter.admit(team, LIMITS) } }.awaitAll()
                        }
                    }
                }

            val stats = limiter.stats()
            assertTrue(stats.unchecked.getValue(FailureCause.TIMEOUT) > 2_000) { "$stats" }
            assertTrue(limiter.ask() is Admission.Admitted)
            assertEquals(emptyList<String>(), logged.filter { it.level == Level.ERROR }.map { "$it" })
            assertTrue(logged.size <= 5) { "${logged.size} lines: ${logged.take(20)}" }
        }
    }

    @Test
    fun `attempts to open a connection to a server that never answers log no address`() {
        ServerSocket(0).use { silent ->
            val limiter = limiter("redis://127.0.0.1:${silent.localPort}")
            val logged =
                everythingLogged {
                    repeat(3) {
                        assertFalse(runBlocking { limiter.warmUp() })
                        // An attempt fails by itself around the time its caller stops waiting.
                        Thread.sleep(500)
                    }
                }

            assertEquals(listOf(Level.WARN), logged.map { it.level }) { "$logged" }
            assertTrue(logged.none { "${silent.localPort}" in it.formattedMessage || it.throwableProxy != null })
        }
    }

    @Test
    fun `a Redis that only answers late keeps its connection`() {
        CuttingProxy(container.host, port).use { proxy ->
            val limiter = warmed(proxy.uri)
            val before = proxy.connections

            proxy.replyDelay = 300
            val start = TimeSource.Monotonic.markNow()
            while (start.elapsedNow() < 7.seconds) assertEquals(Admission.Unchecked, limiter.ask())
            proxy.replyDelay = 0

            await().atMost(Duration.ofSeconds(10)).until { limiter.ask() is Admission.Admitted }
            assertEquals(before, proxy.connections)
        }
    }

    @Test
    fun `a caller that leaves during a decision is cancelled and not counted`() {
        val limiter = warmed(timeout = 5.seconds)
        docker.pauseContainerCmd(container.containerId).exec()
        try {
            runBlocking {
                val call = launch { limiter.admit(team, LIMITS) }
                delay(200.milliseconds)
                val took = measureTime { call.cancelAndJoin() }
                assertTrue(took < 1.seconds) { "took $took" }
            }
        } finally {
            docker.unpauseContainerCmd(container.containerId).exec()
        }

        assertEquals(
            0L,
            limiter
                .stats()
                .unchecked.values
                .sum(),
        )
        assertEquals(emptyList<ILoggingEvent>(), lines.list)
    }

    @Test
    fun `calls that wait for a hung Redis are bounded`() {
        val limiter = warmed(timeout = 3.seconds)
        docker.pauseContainerCmd(container.containerId).exec()
        try {
            runBlocking {
                List(12_000) { async { limiter.admit(team, LIMITS) } }.awaitAll()
            }
        } finally {
            docker.unpauseContainerCmd(container.containerId).exec()
        }

        val unchecked = limiter.stats().unchecked
        assertEquals(12_000L, unchecked.values.sum())
        assertTrue(unchecked.getValue(FailureCause.UNREACHABLE) >= 1_900) { "$unchecked" }
        await().atMost(Duration.ofSeconds(5)).until { limiter.ask() !is Admission.Unchecked }
    }

    @Test
    fun `a Redis out of memory lets calls through with a WARN and no ERROR`() {
        val limiter = warmed()
        TestRedis.connect(uri).use { plain ->
            plain.sync().configSet("maxmemory", "1")
            try {
                assertEquals(Admission.Unchecked, limiter.ask())
            } finally {
                plain.sync().configSet("maxmemory", "0")
            }
        }

        assertEquals(1L, limiter.stats().unchecked.getValue(FailureCause.REFUSED))
        assertEquals(1, count(Level.WARN)) { lines.list.toString() }
        assertEquals(0, count(Level.ERROR)) { lines.list.toString() }
    }

    @Test
    fun `an error of the script lets calls through with one ERROR that holds no text of Redis`() {
        val limiter = warmed()
        TestRedis.connect(uri).use { it.sync().set("llmgw:rl:{$team}", "canary") }

        repeat(5) { assertEquals(Admission.Unchecked, limiter.ask()) }

        assertEquals(5L, limiter.stats().unchecked.getValue(FailureCause.BUG))
        assertEquals(1, count(Level.ERROR)) { lines.list.toString() }
        assertTrue(lines.list.none { "WRONGTYPE" in it.formattedMessage || "script" in it.formattedMessage })
        TestRedis.connect(uri).use { it.sync().del("llmgw:rl:{$team}") }
    }

    private companion object {
        const val REDIS_PORT = 6379
        const val CHARGE = 300L

        /** 10 tokens drain in a second, and the test waits up to 5 s. */
        const val DRAINED = 100L
        val TIMEOUT = 100.milliseconds
        val MARGIN = 400.milliseconds
        val LIMITS = TeamLimits(RequestsPerMinute(1_000_000), TokensPerMinute(600))
    }
}
