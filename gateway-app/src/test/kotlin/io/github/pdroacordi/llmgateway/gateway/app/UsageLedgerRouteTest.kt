package io.github.pdroacordi.llmgateway.gateway.app

import io.github.pdroacordi.llmgateway.gateway.app.chat.FakeChatModelPort
import io.github.pdroacordi.llmgateway.gateway.app.embedding.FakeEmbeddingModelPort
import io.github.pdroacordi.llmgateway.gateway.core.chat.ProviderResult
import io.github.pdroacordi.llmgateway.gateway.core.chat.ProviderStreamEvent
import io.github.pdroacordi.llmgateway.gateway.core.cost.InMemoryUsageLedger
import io.github.pdroacordi.llmgateway.gateway.core.cost.LedgerRow
import io.github.pdroacordi.llmgateway.gateway.core.cost.PriceBook
import io.github.pdroacordi.llmgateway.gateway.core.cost.PriceStorePort
import io.github.pdroacordi.llmgateway.gateway.core.error.ProviderFailure
import io.github.pdroacordi.llmgateway.gateway.core.team.TestKeys
import io.github.pdroacordi.llmgateway.gateway.infra.ledger.BufferedUsageSink
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.flowOf
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import java.net.Socket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/** What each kind of request leaves in the ledger, through the real sink and a fake ledger. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(FakeChatModelPort.Wiring::class, FakeEmbeddingModelPort.Wiring::class)
class UsageLedgerRouteTest(
    @LocalServerPort private val port: Int,
    @Autowired private val chats: FakeChatModelPort,
    @Autowired private val embeddings: FakeEmbeddingModelPort,
    @Autowired private val ledger: InMemoryUsageLedger,
    @Autowired private val context: ApplicationContext,
) {
    private val sink = context.getBean(BufferedUsageSink::class.java)
    private val http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()

    @BeforeEach
    fun reset() {
        chats.reset()
        embeddings.reset()
        ledger.clear()
        val prices = context.getBean(PriceStorePort::class.java)
        val book = context.getBean(PriceBook::class.java)
        book.price(prices, "mock-chat")
        book.price(prices, "mock-embedding")
    }

    @AfterEach
    fun recover() {
        ledger.available = true
    }

    private fun post(
        path: String,
        body: String,
        authorization: String = TestKeys.BEARER,
    ): HttpResponse<String> {
        val request =
            HttpRequest
                .newBuilder(URI.create("http://127.0.0.1:$port$path"))
                .header("Authorization", authorization)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build()
        return http.send(request, HttpResponse.BodyHandlers.ofString())
    }

    private fun chat(body: String = CHAT): HttpResponse<String> = post("/v1/chat/completions", body)

    private fun awaitRows(count: Int): List<LedgerRow> {
        await().atMost(Duration.ofSeconds(5)).until { ledger.rows().size >= count }
        return ledger.rows()
    }

    /** The queue keeps order, so once a later call's row is there, an earlier one that is absent never comes. */
    private fun assertOnlyRowIsOfALaterCall() {
        chats.reset()
        val later = chat().headers().firstValue("x-request-id").get()

        assertEquals(listOf(later), awaitRows(1).map { it.requestId })
    }

    @Test
    fun `a chat, a stream and an embedding each leave one row of the authenticated team`() {
        val replies = listOf(chat(), chat(STREAM), post("/v1/embeddings", EMBEDDING))

        val rows = awaitRows(3).associateBy { it.requestId }

        assertEquals(replies.map { it.headers().firstValue("x-request-id").get() }.toSet(), rows.keys)
        assertEquals(setOf(TestKeys.TEAM_ID.toString()), rows.values.map { it.teamId }.toSet())
        assertEquals(setOf("answered"), rows.values.map { it.outcome }.toSet())
        assertEquals(
            listOf("chat" to 72_000_000L, "chat" to 72_000_000L, "embeddings" to 6_000_000L),
            replies
                .map {
                    rows.getValue(
                        it.headers().firstValue("x-request-id").get(),
                    )
                }.map { it.operation to it.cost },
        )
    }

    @Test
    fun `a wrong key and a bad body leave no row`() {
        assertEquals(401, post("/v1/chat/completions", CHAT, "Bearer not-a-key").statusCode())
        assertEquals(400, chat("{}").statusCode())

        assertOnlyRowIsOfALaterCall()
    }

    @Test
    fun `a rate-limited provider leaves no row, on a chat and on a stream`() {
        val refusal = ProviderFailure.UpstreamRateLimited(null)
        chats.answer = { ProviderResult.Failed(refusal) }
        chats.streamAnswer = { flowOf(ProviderStreamEvent.Failed(refusal)) }

        assertEquals(429, chat().statusCode())
        assertEquals(429, chat(STREAM).statusCode())

        assertOnlyRowIsOfALaterCall()
    }

    @Test
    fun `a client that leaves a non-stream call leaves one row with no tokens`() {
        embeddings.gate = CompletableDeferred()
        embeddings.calls.clear()

        Socket("127.0.0.1", port).use { socket ->
            val head =
                "POST /v1/embeddings HTTP/1.1\r\nHost: localhost\r\nAuthorization: ${TestKeys.BEARER}\r\n" +
                    "Content-Type: application/json\r\nContent-Length: ${EMBEDDING.length}\r\n\r\n"
            socket.getOutputStream().write((head + EMBEDDING).encodeToByteArray())
            await().atMost(Duration.ofSeconds(5)).until { embeddings.calls.isNotEmpty() }
        }

        val row = awaitRows(1).single()
        assertEquals("cancelled" to "usage_unknown", row.outcome to row.unpricedReason)
        assertNull(row.inputTokens)
        assertNull(row.cost)
    }

    @Test
    fun `a ledger outage changes no reply, and the rows come once it is over`() {
        fun HttpResponse<String>.visible() =
            Triple(statusCode(), headers().map().filterKeys { it != "x-request-id" && it != "date" }, body())
        val before = listOf(chat(), chat(STREAM), post("/v1/embeddings", EMBEDDING)).map { it.visible() }
        awaitRows(3)
        ledger.available = false

        val during = listOf(chat(), chat(STREAM), post("/v1/embeddings", EMBEDDING)).map { it.visible() }

        assertEquals(before, during)
        assertEquals(3, ledger.rows().size)
        assertEquals(3, sink.stats().waiting)
        ledger.available = true
        awaitRows(6)
        await().atMost(Duration.ofSeconds(5)).until { sink.stats().waiting == 0L }
        assertEquals(
            0,
            sink
                .stats()
                .lost.values
                .sum(),
        )
    }

    private companion object {
        const val CHAT = """{"model":"mock-chat","messages":[{"role":"user","content":"Hi"}]}"""
        const val STREAM = """{"model":"mock-chat","messages":[{"role":"user","content":"Hi"}],"stream":true}"""
        const val EMBEDDING = """{"model":"mock-embedding","input":"Hi"}"""
    }
}
