package io.github.pdroacordi.llmgateway.gateway.app.cache

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.github.dockerjava.api.DockerClient
import io.github.pdroacordi.llmgateway.gateway.app.auth.PostgresBackedTest
import io.github.pdroacordi.llmgateway.testsupport.SharedPostgres
import io.github.pdroacordi.llmgateway.testsupport.StackImages
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import org.springframework.context.ApplicationContextInitializer
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.test.annotation.DirtiesContext
import org.springframework.test.context.ContextConfiguration
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.context.TestPropertySource
import org.testcontainers.DockerClientFactory
import org.testcontainers.containers.GenericContainer
import java.net.ServerSocket
import java.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimedValue
import kotlin.time.measureTimedValue

/** As `RedisOutageIntegrationTest`, for the cache: absent at the start, there, hung, gone, and back. */
@TestPropertySource(properties = ["llmgw.test.response-cache=redis"])
@ContextConfiguration(initializers = [CacheOutageIntegrationTest.Listening::class])
@DirtiesContext
class CacheOutageIntegrationTest : PostgresBackedTest() {
    /** Boot resets Logback before this runs, and the first line comes while the beans are made. */
    class Listening : ApplicationContextInitializer<ConfigurableApplicationContext> {
        override fun initialize(context: ConfigurableApplicationContext) {
            lines.start()
            (LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME) as Logger).addAppender(lines)
        }
    }

    private fun ask(key: String): TimedValue<String?> =
        measureTimedValue {
            val result = chatAs(key).expectBody().returnResult()
            assertEquals(200, result.status.value())
            result.responseHeaders.getFirst("x-gateway-cache")
        }

    private fun messages(level: Level): List<String> =
        synchronized(lines) { lines.list.toList() }.filter { it.level == level }.map { it.formattedMessage }

    @Test
    fun `every call is answered while Redis is absent, hung or gone, and hits come back with it`() {
        val team = createTeam()
        setCache(team, 3600)
        val key = createKey(team).get("key").stringValue()
        assertEquals(setOf("miss"), List(20) { ask(key).value }.toSet())

        REDIS.start()
        await().atMost(Duration.ofSeconds(5)).until { ask(key).value == "hit" }

        docker.pauseContainerCmd(REDIS.containerId).exec()
        val hung =
            try {
                List(10) { ask(key) }
            } finally {
                docker.unpauseContainerCmd(REDIS.containerId).exec()
            }
        assertEquals(setOf("miss"), hung.map { it.value }.toSet())
        assertTrue(hung.all { it.duration < 500.milliseconds }) { hung.map { it.duration }.toString() }
        await().atMost(Duration.ofSeconds(3)).until { ask(key).value == "hit" }

        docker.stopContainerCmd(REDIS.containerId).withTimeout(1).exec()
        await().atMost(Duration.ofSeconds(2)).until { ask(key).value == "miss" }
        assertEquals(setOf("miss"), List(20) { ask(key).value }.toSet())
        docker.startContainerCmd(REDIS.containerId).exec()
        await().atMost(Duration.ofSeconds(5)).until { ask(key).value == "hit" }

        // The whole test is inside the minute of the first line.
        val warnings = messages(Level.WARN).filter { it.startsWith("Response cache not answering") }
        assertEquals(1, warnings.size) { "$warnings" }
        assertEquals(1, messages(Level.INFO).count { it.startsWith("Response cache answering again") })
        assertEquals(emptyList<String>(), messages(Level.ERROR))
        assertTrue(messages(Level.WARN).none { "$PORT" in it }) { "${messages(Level.WARN)}" }
    }

    private companion object {
        const val REDIS_PORT = 6379
        val lines = ListAppender<ILoggingEvent>()
        val PORT = ServerSocket(0).use { it.localPort }
        val docker: DockerClient = DockerClientFactory.instance().client()
        val DATABASE = SharedPostgres.database("cache_outage")

        private class RedisContainer : GenericContainer<RedisContainer>(StackImages.REDIS)

        val REDIS: GenericContainer<*> =
            RedisContainer()
                .withExposedPorts(REDIS_PORT)
                .also { it.portBindings = listOf("127.0.0.1:$PORT:$REDIS_PORT") }

        @JvmStatic
        @DynamicPropertySource
        fun stores(registry: DynamicPropertyRegistry) {
            register(registry, DATABASE)
            registry.add("llmgw.redis.uri") { "redis://127.0.0.1:$PORT" }
        }

        @JvmStatic
        @AfterAll
        fun stop() {
            (LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME) as Logger).detachAppender(lines)
            REDIS.stop()
        }
    }
}
