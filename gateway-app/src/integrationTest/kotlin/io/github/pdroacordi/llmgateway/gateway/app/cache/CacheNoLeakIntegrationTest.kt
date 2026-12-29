package io.github.pdroacordi.llmgateway.gateway.app.cache

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.github.pdroacordi.llmgateway.gateway.app.auth.PostgresBackedTest
import io.github.pdroacordi.llmgateway.gateway.app.trace.OtlpReceiver
import io.github.pdroacordi.llmgateway.testsupport.SharedPostgres
import io.github.pdroacordi.llmgateway.testsupport.SharedRedis
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import org.springframework.http.HttpHeaders
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.context.TestPropertySource
import java.time.Duration

/** Where the text of a cached call may be: the prompt nowhere, the reply in the entry's value alone. */
@TestPropertySource(properties = ["llmgw.test.response-cache=redis"])
class CacheNoLeakIntegrationTest : PostgresBackedTest() {
    private fun redis(vararg command: String): String =
        SharedRedis.container
            .execInContainer("redis-cli", "--raw", *command)
            .stdout
            .trim()

    @Test
    fun `a stored, a served, an unreadable and a deleted reply leave no text behind`() {
        val lines = ListAppender<ILoggingEvent>()
        val loggers = listOf("io.github.pdroacordi.llmgateway", "org.springframework.web", "org.springframework.http")
        val levels = loggers.associateWith { (LoggerFactory.getLogger(it) as Logger).level }
        val root = LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME) as Logger
        lines.start()
        root.addAppender(lines)
        loggers.forEach { (LoggerFactory.getLogger(it) as Logger).level = Level.TRACE }
        val requestId =
            try {
                callsOfOneTeam()
            } finally {
                loggers.forEach { (LoggerFactory.getLogger(it) as Logger).level = levels[it] }
                root.detachAppender(lines)
            }

        val log = synchronized(lines) { lines.list.map { "${it.formattedMessage} ${it.throwableProxy?.message}" } }
        assertTrue(log.any { "Unreadable cache entries: count=1" in it })
        assertTrue(log.any { "Team cache entries deleted" in it })
        RECEIVER.awaitText(requestId)
        assertTrue("cache_lookup" in RECEIVER.text())
        listOf(PROMPT, COMPLETION).forEach { canary ->
            assertFalse(log.any { canary in it }) { "$canary in the log: ${log.first { canary in it }}" }
            assertFalse(canary in RECEIVER.text()) { "$canary in the export" }
        }
    }

    /** The request ID of the last call. */
    private fun callsOfOneTeam(): String {
        scenario("""{"otherwise":{"content":{"mode":"fixed","text":"$COMPLETION"}}}""")
        val team = createTeam()
        setCache(team, 3600)
        val authorization = mapOf(HttpHeaders.AUTHORIZATION to "Bearer ${createKey(team).get("key").stringValue()}")
        val body = MINIMAL.replace("Hi", PROMPT)

        fun ask(expected: String): String {
            val reply = chat(body, authorization).expectBody(ByteArray::class.java).returnResult()
            assertEquals(expected, reply.responseHeaders.getFirst("x-gateway-cache"))
            assertTrue(COMPLETION in checkNotNull(reply.responseBody).decodeToString())
            return checkNotNull(reply.responseHeaders.getFirst("x-request-id"))
        }

        ask("miss")
        await().atMost(WAIT).until { redis("KEYS", "llmgw:cache:*$team*").isNotEmpty() }
        val name = redis("KEYS", "llmgw:cache:*$team*")
        assertTrue(Regex("""llmgw:cache:v1:\{$team}:[0-9a-f]{64}""").matches(name)) { name }
        val entry = redis("GET", name)
        // The canary was in play, so its absence elsewhere says something.
        assertTrue(COMPLETION in entry) { entry }
        assertFalse(PROMPT in entry) { entry }
        ask("hit")
        redis("SETRANGE", name, "0", "!")
        val last = ask("miss")
        deleteCacheEntries(team)
        return last
    }

    private companion object {
        const val PROMPT = "canary-prompt"
        const val COMPLETION = "canary-completion"
        val WAIT: Duration = Duration.ofSeconds(5)
        val DATABASE = SharedPostgres.database("cache_no_leak")
        val RECEIVER = OtlpReceiver()

        @JvmStatic
        @DynamicPropertySource
        fun stores(registry: DynamicPropertyRegistry) {
            register(registry, DATABASE)
            registry.add("llmgw.redis.uri") { SharedRedis.uri }
            registry.add("llmgw.tracing.otlp-endpoint", RECEIVER::endpoint)
        }

        @JvmStatic
        @AfterAll
        fun stop() = RECEIVER.close()
    }
}
