package io.github.pdroacordi.llmgateway.gateway.app.ratelimit

import io.github.pdroacordi.llmgateway.gateway.app.chat.FakeChatModelPort
import io.github.pdroacordi.llmgateway.gateway.app.embedding.FakeEmbeddingModelPort
import io.github.pdroacordi.llmgateway.gateway.app.ratelimit.LimitedTeams.Companion.CHAT_PATH
import io.github.pdroacordi.llmgateway.gateway.app.ratelimit.LimitedTeams.Companion.EMBEDDING
import io.github.pdroacordi.llmgateway.gateway.app.ratelimit.LimitedTeams.Companion.STREAM
import io.github.pdroacordi.llmgateway.gateway.core.chat.ProviderResult
import io.github.pdroacordi.llmgateway.gateway.core.chat.ProviderStreamEvent
import io.github.pdroacordi.llmgateway.gateway.core.cost.InMemoryUsageLedger
import io.github.pdroacordi.llmgateway.gateway.core.cost.LedgerRow
import io.github.pdroacordi.llmgateway.gateway.core.error.ProviderFailure
import io.github.pdroacordi.llmgateway.gateway.core.ratelimit.InMemoryRateLimiter
import io.github.pdroacordi.llmgateway.gateway.infra.ratelimit.BufferedTokenCharges
import io.github.pdroacordi.llmgateway.gateway.infra.ratelimit.ChargeLoss
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.annotation.Import
import java.net.Socket
import java.time.Duration

/** What each kind of call adds to its team's bucket, against the ledger's row of the same call. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(FakeChatModelPort.Wiring::class, FakeEmbeddingModelPort.Wiring::class)
class TokenChargeRouteTest(
    @LocalServerPort private val port: Int,
    @Autowired private val chats: FakeChatModelPort,
    @Autowired private val embeddings: FakeEmbeddingModelPort,
    @Autowired private val ledger: InMemoryUsageLedger,
    @Autowired private val limiter: InMemoryRateLimiter,
    @Autowired private val charges: BufferedTokenCharges,
) {
    private val teams = LimitedTeams(port)
    private val team = teams.team(tokens = 1_000_000)

    @BeforeEach
    fun reset() {
        chats.reset()
        embeddings.reset()
        ledger.clear()
    }

    @AfterEach
    fun recover() {
        limiter.available = true
    }

    private fun charged(): List<Long> = limiter.charges.filter { it.team.toString() == team.id }.map { it.tokens }

    private fun awaitRow(): LedgerRow {
        await().atMost(WAIT).until { ledger.rows().isNotEmpty() }
        return ledger.rows().single()
    }

    private fun LedgerRow.tokens(): Long = checkNotNull(inputTokens) + checkNotNull(outputTokens)

    /** Sends a request and leaves once [ready] is true. */
    private fun leave(
        path: String,
        body: String,
        ready: (Socket) -> Boolean,
    ) {
        Socket("127.0.0.1", port).use { socket ->
            val head =
                "POST $path HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer ${team.key}\r\n" +
                    "Content-Type: application/json\r\nContent-Length: ${body.length}\r\n\r\n"
            socket.getOutputStream().write((head + body).encodeToByteArray())
            await().atMost(WAIT).until { ready(socket) }
        }
    }

    private fun assertChargedAsTheLedgerSays() {
        val row = awaitRow()
        await().atMost(WAIT).until { charged().isNotEmpty() }
        assertEquals(listOf(row.tokens()), charged())
    }

    /** The queue keeps order, so once a later call is charged, an earlier one that is absent never comes. */
    private fun assertOnlyALaterCallIsCharged() {
        chats.reset()
        teams.chat(team.key)
        await().atMost(WAIT).until { charged().isNotEmpty() }
        assertEquals(listOf(FakeChatModelPort.USAGE.totalTokens.value), charged())
    }

    @Test
    fun `a chat is charged what its ledger row says`() {
        assertEquals(200, teams.chat(team.key).statusCode())

        assertChargedAsTheLedgerSays()
    }

    @Test
    fun `a stream is charged what its ledger row says`() {
        assertTrue("[DONE]" in teams.chat(team.key, STREAM).body())

        assertChargedAsTheLedgerSays()
    }

    @Test
    fun `an embedding is charged what its ledger row says`() {
        assertEquals(200, teams.send("POST", "/v1/embeddings", EMBEDDING, "Bearer ${team.key}").statusCode())

        assertChargedAsTheLedgerSays()
    }

    @Test
    fun `a stream that fails after its first chunk is charged its estimate`() {
        chats.streamAnswer = {
            flowOf(FakeChatModelPort.chunk("Hi"), ProviderStreamEvent.Failed(ProviderFailure.UpstreamError))
        }

        teams.chat(team.key, STREAM)

        assertChargedAsTheLedgerSays()
        assertEquals(true, ledger.rows().single().usageEstimated)
    }

    @Test
    fun `a stream its client leaves is charged its estimate`() {
        chats.streamAnswer = {
            flow {
                emit(FakeChatModelPort.chunk("Hi"))
                awaitCancellation()
            }
        }

        leave(CHAT_PATH, STREAM) { it.getInputStream().available() > 0 }

        assertChargedAsTheLedgerSays()
        assertEquals("cancelled", ledger.rows().single().outcome)
    }

    @Test
    fun `a call the provider refuses is charged nothing`() {
        chats.answer = { ProviderResult.Failed(ProviderFailure.UpstreamRateLimited(null)) }

        assertEquals(429, teams.chat(team.key).statusCode())

        assertOnlyALaterCallIsCharged()
    }

    @Test
    fun `a non-stream call its client leaves is charged nothing`() {
        embeddings.gate = CompletableDeferred()

        leave("/v1/embeddings", EMBEDDING) { embeddings.calls.isNotEmpty() }

        assertEquals("usage_unknown", awaitRow().unpricedReason)
        assertOnlyALaterCallIsCharged()
    }

    @Test
    fun `a limiter that stops answering changes no reply but the limit headers`() {
        fun replies() = listOf(teams.chat(team.key), teams.chat(team.key, STREAM)).map { it.statusCode() to it.body() }
        val before = replies()
        await().atMost(WAIT).until { charges.stats().waiting == 0L }
        val lost = charges.stats().lost.getValue(ChargeLoss.FAILED)
        limiter.available = false

        assertEquals(before, replies())

        await().atMost(WAIT).until { charges.stats().lost.getValue(ChargeLoss.FAILED) == lost + 2 }
    }

    private companion object {
        val WAIT: Duration = Duration.ofSeconds(5)
    }
}
