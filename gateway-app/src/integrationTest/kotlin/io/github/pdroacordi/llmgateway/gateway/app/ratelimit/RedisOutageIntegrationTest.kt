package io.github.pdroacordi.llmgateway.gateway.app.ratelimit

import com.github.dockerjava.api.DockerClient
import io.github.pdroacordi.llmgateway.gateway.app.auth.PostgresBackedTest
import io.github.pdroacordi.llmgateway.testsupport.SharedPostgres
import io.github.pdroacordi.llmgateway.testsupport.StackImages
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.test.annotation.DirtiesContext
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.context.TestPropertySource
import org.testcontainers.DockerClientFactory
import org.testcontainers.containers.GenericContainer
import java.net.ServerSocket
import java.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimedValue
import kotlin.time.measureTimedValue

/**
 * A gateway whose Redis is absent at the start, comes, hangs, and goes. The container is private, and its host port is
 * fixed before it exists. The context is closed after the test, or it would look for that port in every later one.
 */
@TestPropertySource(properties = ["llmgw.test.rate-limiter=redis"])
@ExtendWith(OutputCaptureExtension::class)
@DirtiesContext
class RedisOutageIntegrationTest : PostgresBackedTest() {
    private class Reply(
        val status: Int,
        val limited: Boolean,
    )

    private fun ask(key: String): TimedValue<Reply> =
        measureTimedValue {
            val result = chatAs(key).expectBody().returnResult()
            Reply(result.status.value(), result.responseHeaders.containsHeader("x-ratelimit-limit-requests"))
        }

    private fun assertUnchecked(calls: List<TimedValue<Reply>>) {
        assertEquals(setOf(200), calls.map { it.value.status }.toSet())
        assertTrue(calls.none { it.value.limited })
    }

    private fun CapturedOutput.count(text: String): Int = all.lines().count { text in it }

    private fun limitedTeam(requests: Long): String {
        val team = createTeam()
        setLimits(team, requests)
        return createKey(team).get("key").stringValue()
    }

    @Test
    fun `calls pass while Redis is away, and the limit holds within two seconds of its return`(output: CapturedOutput) {
        val key = limitedTeam(requests = 1)
        assertUnchecked(List(20) { ask(key) })

        REDIS.start()
        await().atMost(Duration.ofSeconds(5)).until { ask(key).value.limited }
        await().atMost(Duration.ofSeconds(2)).until { ask(key).value.status == 429 }

        docker.pauseContainerCmd(REDIS.containerId).exec()
        val hung =
            try {
                List(10) { ask(key) }
            } finally {
                docker.unpauseContainerCmd(REDIS.containerId).exec()
            }
        assertUnchecked(hung)
        assertTrue(hung.all { it.duration < 600.milliseconds }) { hung.map { it.duration }.toString() }
        await().atMost(Duration.ofSeconds(2)).until { ask(key).value.limited }

        docker.stopContainerCmd(REDIS.containerId).withTimeout(1).exec()
        await().atMost(Duration.ofSeconds(2)).until { !ask(key).value.limited }
        val stopped = List(20) { ask(key) }
        assertUnchecked(stopped)
        val total = stopped.fold(0.seconds) { sum, call -> sum + call.duration }
        assertTrue(total < 2.seconds) { "20 calls took $total" }

        // The whole test is inside the minute of the first line.
        assertEquals(1, output.count("Rate limits not enforced")) { output.all }
        assertEquals(1, output.count("Rate limits enforced again")) { output.all }
        assertFalse(
            PORT.toString() in
                output.all
                    .lines()
                    .filter { "redis" in it.lowercase() }
                    .joinToString(),
        )
        assertFalse(" ERROR " in output.all) { output.all }
    }

    private companion object {
        const val REDIS_PORT = 6379
        val PORT = ServerSocket(0).use { it.localPort }
        val docker: DockerClient = DockerClientFactory.instance().client()
        val DATABASE = SharedPostgres.database("redis_outage")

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
            REDIS.stop()
        }
    }
}
