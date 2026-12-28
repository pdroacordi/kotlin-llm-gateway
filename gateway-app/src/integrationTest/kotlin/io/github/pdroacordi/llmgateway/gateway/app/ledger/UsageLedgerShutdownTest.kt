package io.github.pdroacordi.llmgateway.gateway.app.ledger

import com.github.dockerjava.api.DockerClient
import io.github.pdroacordi.llmgateway.gateway.app.admin.replicaArguments
import io.github.pdroacordi.llmgateway.gateway.app.isolatedGateway
import io.github.pdroacordi.llmgateway.gateway.core.team.TestKeys
import io.github.pdroacordi.llmgateway.gateway.infra.ledger.BufferedUsageSink
import io.github.pdroacordi.llmgateway.gateway.infra.ledger.LossReason
import io.github.pdroacordi.llmgateway.testsupport.PostgresDatabase
import io.github.pdroacordi.llmgateway.testsupport.SharedMockProvider
import io.github.pdroacordi.llmgateway.testsupport.StackImages
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.context.ConfigurableApplicationContext
import org.testcontainers.DockerClientFactory
import org.testcontainers.postgresql.PostgreSQLContainer
import tools.jackson.databind.json.JsonMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.concurrent.CompletableFuture
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime

/** Closes real gateways with events still queued. A private container, because one test pauses it. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@ExtendWith(OutputCaptureExtension::class)
class UsageLedgerShutdownTest {
    private val http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()
    private val json = JsonMapper.builder().build()
    private val docker: DockerClient = DockerClientFactory.instance().client()
    private val container = PostgreSQLContainer(StackImages.POSTGRES)
    private lateinit var database: PostgresDatabase

    @BeforeAll
    fun start() {
        container.start()
        database =
            PostgresDatabase(
                container.host,
                container.firstMappedPort,
                container.databaseName,
                container.username,
                container.password,
            )
    }

    @AfterAll
    fun stop() {
        container.stop()
    }

    @BeforeEach
    fun resetMock() {
        SharedMockProvider.reset()
    }

    private fun gateway(vararg more: String): ConfigurableApplicationContext =
        isolatedGateway().run(
            *replicaArguments(
                database,
                "--llmgw.providers.openai.base-url=${SharedMockProvider.baseUrl}/v1",
                *more,
            ),
        )

    private fun request(
        url: String,
        body: String,
        authorization: String,
        method: String = "POST",
    ): HttpRequest =
        HttpRequest
            .newBuilder(URI.create(url))
            .header("Authorization", authorization)
            .header("Content-Type", "application/json")
            .method(method, HttpRequest.BodyPublishers.ofString(body))
            .build()

    private fun ConfigurableApplicationContext.url(path: String): String =
        "http://127.0.0.1:${environment.getProperty("local.server.port")}$path"

    private fun ConfigurableApplicationContext.created(
        path: String,
        body: String,
        member: String,
    ): String {
        val reply =
            http.send(request(url(path), body, TestKeys.ADMIN_BEARER), HttpResponse.BodyHandlers.ofString())
        assertEquals(201, reply.statusCode())
        return json.readTree(reply.body()).get(member).stringValue()
    }

    private fun ConfigurableApplicationContext.bearer(): String {
        val team = created("/admin/v1/teams", """{"name":"team-${System.nanoTime()}"}""", "id")
        return "Bearer " + created("/admin/v1/teams/$team/keys", """{"name":"key"}""", "key")
    }

    /** [CALLS] answered chats, their request IDs. */
    private fun ConfigurableApplicationContext.chats(bearer: String): Set<String> =
        List(CALLS) { http.sendAsync(request(url(ROUTE), CHAT, bearer), HttpResponse.BodyHandlers.ofString()) }
            .map { it.join() }
            .onEach { assertEquals(200, it.statusCode()) }
            .map { it.headers().firstValue("x-request-id").get() }
            .toSet()

    private fun stored(): Set<String> = LedgerRows.all(database).map { it["request_id"].toString() }.toSet()

    @Test
    fun `a normal shutdown right after 200 calls writes all their rows`(output: CapturedOutput) {
        val context = gateway()
        val sink = context.getBean(BufferedUsageSink::class.java)
        val calls = context.chats(context.bearer())

        context.close()

        assertEquals(CALLS, calls.size)
        assertEquals(calls, stored() intersect calls)
        assertEquals(
            0,
            sink
                .stats()
                .lost.values
                .sum(),
        )
        assertTrue("Usage ledger store unavailable" !in output.all) { "the pool closed before the sink" }
    }

    @Test
    fun `with Postgres hung a shutdown ends in time, with one ERROR that counts what it lost`(output: CapturedOutput) {
        val context = gateway("--llmgw.usage-ledger.shutdown-timeout=$SHUTDOWN_TIMEOUT")
        val sink = context.getBean(BufferedUsageSink::class.java)
        val bearer = context.bearer()
        context.chats(bearer)
        docker.pauseContainerCmd(container.containerId).exec()
        val took: Duration
        try {
            context.chats(bearer)
            took = measureTime { context.close() }
        } finally {
            docker.unpauseContainerCmd(container.containerId).exec()
        }

        val lost = sink.stats().lost.getValue(LossReason.SHUTDOWN)
        assertTrue(took < SHUTDOWN_TIMEOUT + REACTOR_QUIET_PERIOD + 2.seconds) { "took $took" }
        assertTrue(lost in 1..2L * CALLS) { sink.stats().toString() }
        val errors = output.all.lines().filter { "Usage events lost" in it }
        assertEquals(1, errors.size) { errors.toString() }
        assertTrue("reason=shutdown lost=$lost sinceStart=$lost" in errors.single()) { errors.single() }
    }

    // COST-02 claim U5.
    @Test
    fun `a stream the grace period cuts has its row, or is counted as closed`() {
        val words = "word ".repeat(400)
        scenario("""{"otherwise":{"latency":{"perTokenMs":50},"content":{"mode":"fixed","text":"$words"}}}""")
        val context = gateway("--spring.lifecycle.timeout-per-shutdown-phase=1s")
        val sink = context.getBean(BufferedUsageSink::class.java)
        val stream =
            http
                .sendAsync(
                    request(context.url(ROUTE), STREAM, context.bearer()),
                    HttpResponse.BodyHandlers.ofInputStream(),
                ).join()
        val requestId = stream.headers().firstValue("x-request-id").get()
        val reading = CompletableFuture.runAsync { runCatching { stream.body().readAllBytes() } }

        context.close()
        reading.join()

        val stats = sink.stats()
        assertEquals(1, stats.recorded)
        assertEquals(1, stats.written + stats.lost.getValue(LossReason.CLOSED))
        assertEquals(stats.written == 1L, requestId in stored())
    }

    private fun scenario(body: String) {
        val url = "${SharedMockProvider.baseUrl}/__mock/scenarios/mock-chat"
        val reply = http.send(request(url, body, "none", "PUT"), HttpResponse.BodyHandlers.discarding())
        assertEquals(204, reply.statusCode())
    }

    private companion object {
        const val CALLS = 200
        val SHUTDOWN_TIMEOUT = 2.seconds

        // What every close of `isolatedGateway` waits for its own event loops, ledger or not.
        val REACTOR_QUIET_PERIOD = 2.seconds
        const val ROUTE = "/v1/chat/completions"
        const val CHAT = """{"model":"mock-chat","messages":[{"role":"user","content":"Hi"}]}"""
        const val STREAM = """{"model":"mock-chat","messages":[{"role":"user","content":"Hi"}],"stream":true}"""
    }
}
