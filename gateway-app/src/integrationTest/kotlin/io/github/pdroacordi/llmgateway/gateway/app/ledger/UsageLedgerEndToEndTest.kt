package io.github.pdroacordi.llmgateway.gateway.app.ledger

import io.github.pdroacordi.llmgateway.gateway.app.auth.PostgresBackedTest
import io.github.pdroacordi.llmgateway.gateway.core.cost.UsageLedgerPort
import io.github.pdroacordi.llmgateway.gateway.core.team.TestKeys
import io.github.pdroacordi.llmgateway.gateway.infra.postgres.PostgresUsageLedger
import io.github.pdroacordi.llmgateway.testsupport.SharedPostgres
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.context.TestPropertySource
import org.springframework.test.web.reactive.server.EntityExchangeResult
import java.net.Socket

/** From prices entered over HTTP to a row, on both adapters. The prices are invented. */
@TestPropertySource(properties = ["llmgw.providers.anthropic.enabled=true"])
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class UsageLedgerEndToEndTest(
    @Autowired private val ledger: UsageLedgerPort,
) : PostgresBackedTest() {
    private lateinit var team: String
    private lateinit var bearer: String

    @BeforeAll
    fun pricesAndTeam() {
        addPrice("openai", MODEL, """"input":"2","output":"8","cache_read":"0.5"""")
        addPrice("openai", EMBED, """"input":"0.03","output":"0"""")
        addPrice("anthropic", CLAUDE, """"input":"3","output":"15","cache_read":"0.30","cache_write":"3.75"""")
        team = createTeam()
        bearer = "Bearer ${createKey(team).get("key").stringValue()}"
        // A request ID keeps milliseconds, so a call in the same one as a price could be before it.
        Thread.sleep(5)
    }

    private fun addPrice(
        provider: String,
        model: String,
        rates: String,
    ) {
        admin
            .post()
            .uri("/admin/v1/prices")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(
                """{"provider":"$provider","model":"$model","usd_per_million_tokens":{$rates}}""".encodeToByteArray(),
            ).exchange()
            .expectStatus()
            .isCreated
    }

    private fun post(
        path: String,
        body: String,
    ): EntityExchangeResult<ByteArray> =
        gateway
            .post()
            .uri(path)
            .contentType(MediaType.APPLICATION_JSON)
            .header(HttpHeaders.AUTHORIZATION, bearer)
            .bodyValue(body.encodeToByteArray())
            .exchange()
            .expectBody(ByteArray::class.java)
            .returnResult()

    /** Over a raw socket, which the test closes as a client that goes away. */
    private fun send(
        socket: Socket,
        body: String,
    ) {
        socket.soTimeout = SOCKET_TIMEOUT_MS
        val request = rawRequest(body).replace(TestKeys.BEARER, bearer)
        socket.getOutputStream().write(request.encodeToByteArray())
    }

    private val EntityExchangeResult<ByteArray>.requestId: String
        get() = checkNotNull(responseHeaders.getFirst("x-request-id"))

    private fun rowOf(requestId: String): Row = LedgerRows.awaitOne(DATABASE, requestId)

    private fun body(
        model: String,
        more: String = "",
    ): String = """{"model":"$model","messages":[{"role":"user","content":"Hi"}]$more}"""

    @Test
    fun `the real ledger is the one in use`() {
        assertTrue(ledger is PostgresUsageLedger) { ledger::class.toString() }
    }

    // OpenAI: 90 x 2 + 10 x 0.5 + 40 x 8 = 505. Anthropic: 90 x 3 + 10 x 0.30 + 40 x 15 = 873. Millionths of a USD.
    @ParameterizedTest
    @CsvSource(
        "mock-chat, openai, 505000000, 0.000505",
        "mock-claude, anthropic, 873000000, 0.000873",
    )
    fun `a chat's row, header and hand-computed cost agree, and so do a stream's`(
        model: String,
        provider: String,
        picoUsd: Long,
        usd: String,
    ) {
        scenario("""{"otherwise":{"usage":{"promptTokens":100,"completionTokens":40,"cachedTokens":10}}}""", model)

        val chat = post(ROUTE, body(model))
        val stream = post(ROUTE, body(model, ""","stream":true,"stream_options":{"include_usage":true}"""))

        assertEquals(usd, chat.responseHeaders.getFirst(COST))
        val frames = checkNotNull(stream.responseBody).decodeToString()
        assertTrue(""""cost_usd":"$usd"""" in frames) { frames }
        listOf(chat, stream).map { rowOf(it.requestId) }.forEach { row ->
            assertEquals(picoUsd, row["cost"])
            assertEquals(listOf(100L, 40L, 10L), TOKENS.map { row[it] })
            assertEquals(
                listOf(team, "chat", "answered"),
                listOf(row["team_id"].toString(), row["operation"], row["outcome"]),
            )
            assertEquals(listOf(provider, model, false), listOf(row["provider"], row["model"], row["usage_estimated"]))
            assertEquals(0, row["call_index"])
            assertTrue(row["price_id"] != null)
            assertNull(row["unpriced_reason"])
        }
    }

    @Test
    fun `an embedding's row, header and hand-computed cost agree`() {
        scenario("""{"otherwise":{"usage":{"promptTokens":100}}}""", EMBED)

        val reply = post("/v1/embeddings", """{"model":"$EMBED","input":"Hi","dimensions":4}""")

        assertEquals("0.000003", reply.responseHeaders.getFirst(COST))
        val row = rowOf(reply.requestId)
        assertEquals(
            listOf("embeddings", 3_000_000L, 100L, 0L),
            listOf("operation", "cost", *TOKENS_IN_OUT).map(row::get),
        )
    }

    @Test
    fun `a model with no price has a row with its tokens and the reason, and no cost header`() {
        val reply = post(ROUTE, body("mock-with-no-price"))

        assertEquals(200, reply.status.value())
        assertNull(reply.responseHeaders.getFirst(COST))
        val row = rowOf(reply.requestId)
        assertEquals("no_price", row["unpriced_reason"])
        assertNull(row["cost"])
        assertTrue(row["input_tokens"] as Long > 0)
    }

    @Test
    fun `a provider's 429 leaves no row, on a chat and on a stream`() {
        scenario("""{"otherwise":{"error":{"status":429}}}""")
        val refused = listOf(post(ROUTE, body(MODEL)), post(ROUTE, body(MODEL, ""","stream":true""")))
        assertEquals(listOf(429, 429), refused.map { it.status.value() })
        resetMock()

        // The queue keeps order, so once this row is there an earlier one would be too.
        rowOf(post(ROUTE, body(MODEL)).requestId)

        assertTrue(refused.all { LedgerRows.of(DATABASE, it.requestId).isEmpty() })
    }

    @Test
    fun `a stream the client cuts has a priced row flagged as an estimate`() {
        val words = "word ".repeat(200)
        scenario("""{"otherwise":{"latency":{"perTokenMs":50},"content":{"mode":"fixed","text":"$words"}}}""")

        val requestId =
            Socket("127.0.0.1", port).use { socket ->
                send(socket, STREAM)
                val seen = StringBuilder()
                while ("word" !in seen) seen.append(socket.getInputStream().read().toChar())
                checkNotNull(Regex("(?i)x-request-id: (\\S+)").find(seen)).groupValues[1]
            }

        val row = rowOf(requestId)
        assertEquals(
            listOf("cancelled", true, null),
            listOf("outcome", "usage_estimated", "unpriced_reason").map(row::get),
        )
        val expected = (row["input_tokens"] as Long) * 2_000_000 + (row["output_tokens"] as Long) * 8_000_000
        assertEquals(expected, row["cost"])
        assertTrue(row["output_tokens"] as Long > 0)
    }

    @Test
    fun `a non-stream call the client leaves has a row with no tokens`() {
        scenario("""{"otherwise":{"fault":{"kind":"hang"}}}""")
        val before = lastSeq()
        Socket("127.0.0.1", port).use { socket ->
            send(socket, body(MODEL))
            eventually { lastSeq() > before }
        }

        val requestId = journal().single().at("/headers/x-client-request-id/0").stringValue()
        val row = rowOf(requestId)
        assertEquals(listOf("cancelled", "usage_unknown"), listOf(row["outcome"], row["unpriced_reason"]))
        assertTrue((TOKENS + listOf("cost", "price_id", "usage_estimated")).all { row[it] == null }) { row.toString() }
    }

    @Test
    fun `no text of a prompt or a completion is in a row`() {
        scenario("""{"otherwise":{"content":{"mode":"fixed","text":"canary-completion"}}}""")

        val reply = post(ROUTE, body(MODEL).replace("Hi", "canary-prompt"))

        assertTrue("canary-completion" in checkNotNull(reply.responseBody).decodeToString())
        assertFalse("canary" in rowOf(reply.requestId).toString())
    }

    private companion object {
        const val CLAUDE = "mock-claude"
        const val EMBED = "mock-embed"
        const val COST = "x-gateway-cost-usd"
        val TOKENS = listOf("input_tokens", "output_tokens", "cached_input_tokens")
        val TOKENS_IN_OUT = arrayOf("input_tokens", "output_tokens")
        val DATABASE = SharedPostgres.database("usage_ledger_end_to_end")

        @JvmStatic
        @DynamicPropertySource
        fun database(registry: DynamicPropertyRegistry) {
            register(registry, DATABASE)
        }
    }
}
