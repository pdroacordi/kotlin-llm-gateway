package io.github.pdroacordi.llmgateway.gateway.infra.redis

import io.github.pdroacordi.llmgateway.gateway.core.ratelimit.Admission
import io.github.pdroacordi.llmgateway.gateway.core.ratelimit.RequestsPerMinute
import io.github.pdroacordi.llmgateway.gateway.core.ratelimit.TeamLimits
import io.github.pdroacordi.llmgateway.gateway.core.team.TeamId
import io.github.pdroacordi.llmgateway.testsupport.StackImages
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.testcontainers.containers.GenericContainer
import kotlin.uuid.Uuid

/** A private container, whose default user and one more each have a password. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RedisAuthenticationIntegrationTest {
    private class RedisContainer : GenericContainer<RedisContainer>(StackImages.REDIS)

    private val container =
        RedisContainer()
            .withExposedPorts(REDIS_PORT)
            .withCommand(
                "redis-server",
                "--requirepass",
                "default-pass",
                "--user",
                "gateway",
                "on",
                ">user-pass",
                "~*",
                "+@all",
            )

    @BeforeAll
    fun start() = container.start()

    @AfterAll
    fun stop() = container.stop()

    @ParameterizedTest
    @CsvSource(
        ",             default-pass, true",
        "gateway,      user-pass,    true",
        ",             wrong,        false",
        "gateway,      default-pass, false",
        ",             ,             false",
    )
    fun `the user and the password decide whether limits hold`(
        username: String?,
        password: String?,
        holds: Boolean,
    ) {
        val uri = "redis://${container.host}:${container.getMappedPort(REDIS_PORT)}"
        RedisConnection.ofText(RedisSettings(uri, username, password, TestRedis.PATIENT)).use { connection ->
            val limiter = RedisRateLimiter(connection, TestRedis.PATIENT)
            runBlocking {
                assertEquals(holds, limiter.warmUp())
                val admission = limiter.admit(TeamId(Uuid.random()), TeamLimits(RequestsPerMinute(5), null))
                assertEquals(holds, admission is Admission.Admitted) { "$admission" }
            }
        }
    }

    private companion object {
        const val REDIS_PORT = 6379
    }
}
