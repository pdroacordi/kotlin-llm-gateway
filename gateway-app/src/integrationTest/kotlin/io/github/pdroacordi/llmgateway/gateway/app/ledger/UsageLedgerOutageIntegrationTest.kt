package io.github.pdroacordi.llmgateway.gateway.app.ledger

import com.github.dockerjava.api.DockerClient
import io.github.pdroacordi.llmgateway.gateway.app.auth.PostgresBackedTest
import io.github.pdroacordi.llmgateway.gateway.infra.ledger.BufferedUsageSink
import io.github.pdroacordi.llmgateway.testsupport.PostgresDatabase
import io.github.pdroacordi.llmgateway.testsupport.StackImages
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.testcontainers.DockerClientFactory
import org.testcontainers.postgresql.PostgreSQLContainer
import java.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimedValue
import kotlin.time.measureTimedValue

/** A private container, because a pause would hit every other suite on a shared one. */
@ExtendWith(OutputCaptureExtension::class)
class UsageLedgerOutageIntegrationTest(
    @Autowired private val sink: BufferedUsageSink,
) : PostgresBackedTest() {
    private fun chatted(key: String): TimedValue<String> =
        measureTimedValue {
            val result = chatAs(key).expectBody().returnResult()
            assertEquals(200, result.status.value())
            checkNotNull(result.responseHeaders.getFirst("x-request-id"))
        }

    @Test
    fun `with Postgres hung, calls answer in their usual time and every row is there once it is back`(
        output: CapturedOutput,
    ) {
        val key = createKey(createTeam()).get("key").stringValue()
        val before = chatted(key).value
        LedgerRows.awaitOne(DATABASE, before)

        docker.pauseContainerCmd(POSTGRES.containerId).exec()
        val during =
            try {
                val calls = List(CALLS) { chatted(key) }
                // Past the append's 2 s deadline, so the writer has seen the outage.
                await().atMost(Duration.ofSeconds(5)).until { "Usage ledger appends fail" in output.all }
                assertEquals(CALLS.toLong(), sink.stats().waiting)
                calls
            } finally {
                docker.unpauseContainerCmd(POSTGRES.containerId).exec()
            }

        assertTrue(during.all { it.duration < 500.milliseconds }) { during.map { it.duration }.toString() }
        await().atMost(Duration.ofSeconds(20)).until { sink.stats().waiting == 0L }
        val rows = LedgerRows.all(DATABASE).map { it["request_id"].toString() }
        assertEquals((during.map { it.value } + before).sorted(), rows.sorted())
        assertEquals(
            0,
            sink
                .stats()
                .lost.values
                .sum(),
        )
        assertEquals(1, output.all.lines().count { "Usage ledger appends fail" in it })
        assertEquals(1, output.all.lines().count { "Usage ledger appends work again" in it })
    }

    private companion object {
        const val CALLS = 20
        val docker: DockerClient = DockerClientFactory.instance().client()
        val POSTGRES: PostgreSQLContainer = PostgreSQLContainer(StackImages.POSTGRES).also { it.start() }
        val DATABASE =
            PostgresDatabase(
                POSTGRES.host,
                POSTGRES.firstMappedPort,
                POSTGRES.databaseName,
                POSTGRES.username,
                POSTGRES.password,
            )

        @JvmStatic
        @DynamicPropertySource
        fun database(registry: DynamicPropertyRegistry) {
            register(registry, DATABASE)
        }

        @JvmStatic
        @AfterAll
        fun stop() {
            POSTGRES.stop()
        }
    }
}
