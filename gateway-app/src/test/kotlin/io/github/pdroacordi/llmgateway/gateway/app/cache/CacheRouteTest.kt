package io.github.pdroacordi.llmgateway.gateway.app.cache

import io.github.pdroacordi.llmgateway.gateway.app.chat.FakeChatModelPort
import io.github.pdroacordi.llmgateway.gateway.app.embedding.FakeEmbeddingModelPort
import io.github.pdroacordi.llmgateway.gateway.app.ratelimit.LimitedTeams
import io.github.pdroacordi.llmgateway.gateway.app.ratelimit.LimitedTeams.Companion.CHAT
import io.github.pdroacordi.llmgateway.gateway.app.ratelimit.LimitedTeams.Companion.EMBEDDING
import io.github.pdroacordi.llmgateway.gateway.app.ratelimit.LimitedTeams.Companion.STREAM
import io.github.pdroacordi.llmgateway.gateway.app.ratelimit.LimitedTeams.Companion.header
import io.github.pdroacordi.llmgateway.gateway.core.cache.InMemoryResponseCache
import io.github.pdroacordi.llmgateway.gateway.core.chat.AssistantMessage
import io.github.pdroacordi.llmgateway.gateway.core.chat.FinishReason
import io.github.pdroacordi.llmgateway.gateway.core.chat.ProviderResult
import io.github.pdroacordi.llmgateway.gateway.core.cost.InMemoryUsageLedger
import io.github.pdroacordi.llmgateway.gateway.core.error.ProviderFailure
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.annotation.Import
import java.net.http.HttpResponse
import java.time.Duration

/** The contract of CACHE-01 section 4 over a socket. The provider numbers its answers, so an old one shows. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(FakeChatModelPort.Wiring::class, FakeEmbeddingModelPort.Wiring::class)
class CacheRouteTest(
    @LocalServerPort port: Int,
    @Autowired private val provider: FakeChatModelPort,
    @Autowired private val cache: InMemoryResponseCache,
    @Autowired private val ledger: InMemoryUsageLedger,
) {
    private val teams = LimitedTeams(port)

    @BeforeEach
    fun reset() {
        provider.reset()
        provider.answer = { ProviderResult.Completed(numbered(), FakeChatModelPort.USAGE) }
        cache.clear()
        ledger.clear()
    }

    @AfterEach
    fun recover() {
        cache.available = true
    }

    private fun numbered() =
        FakeChatModelPort.completion(provider.calls.last()).let { completion ->
            val message = AssistantMessage("answer ${provider.calls.size}")
            completion.copy(choices = completion.choices.map { it.copy(message = message) })
        }

    private fun cached(ttl: Int? = 3600): LimitedTeams.Team = teams.team().also { teams.cache(it.id, ttl) }

    private fun LimitedTeams.Team.entries(): Int = cache.keys.count { it.team.toString() == id }

    private fun LimitedTeams.Team.awaitEntries(count: Int = 1) {
        await().atMost(WAIT).until { entries() == count }
    }

    private fun LimitedTeams.Team.chat(
        vararg headers: Pair<String, String>,
        body: String = CHAT,
    ): HttpResponse<String> = teams.chat(key, body, headers.toList())

    private fun HttpResponse<String>.isAnswer(
        number: Int,
        status: String?,
    ) {
        assertEquals(200, statusCode())
        assertTrue("\"answer $number\"" in body()) { "answer $number expected: ${body()}" }
        assertEquals(status, header("x-gateway-cache"))
    }

    @Test
    fun `the same chat twice is a miss and then the same bytes with no provider call`() {
        val team = cached()

        val first = team.chat()
        team.awaitEntries()
        val second = team.chat()

        first.isAnswer(1, "miss")
        second.isAnswer(1, "hit")
        assertEquals(first.body(), second.body())
        assertEquals(1, provider.calls.size)
        assertNotEquals(first.header("x-request-id"), second.header("x-request-id"))
        assertEquals("openai", second.header("x-gateway-deployment"))
        assertEquals("0", second.header("x-gateway-cost-usd"))
        assertEquals("application/json", second.header("content-type"))
        assertTrue(checkNotNull(second.header("age")).toLong() in 0..5)
        assertEquals(null, first.header("age"))
    }

    @Test
    fun `a team with the cache off has no cache header and nothing stored`() {
        val team = cached(ttl = null)

        team.chat().isAnswer(1, null)
        team.chat().isAnswer(2, null)

        assertEquals(0, team.entries())
    }

    @Test
    fun `two teams that send the same request do not share an answer`() {
        val one = cached()
        val other = cached()

        one.chat().isAnswer(1, "miss")
        one.awaitEntries()
        other.chat().isAnswer(2, "miss")
        other.awaitEntries()

        one.chat().isAnswer(1, "hit")
        other.chat().isAnswer(2, "hit")
    }

    @Test
    fun `two keys of a team share an answer`() {
        val team = cached()
        team.chat()
        team.awaitEntries()

        teams.chat(teams.key(team.id)).isAnswer(1, "hit")
    }

    @Test
    fun `a hit uses one request and no tokens, and leaves no ledger row`() {
        val team = teams.team(requests = 100, tokens = 1_000)
        teams.cache(team.id, 3600)
        team.chat()
        team.awaitEntries()
        await().atMost(WAIT).until { ledger.rows().size == 1 }

        val hits = List(3) { team.chat() }

        val requests = hits.map { checkNotNull(it.header("x-ratelimit-remaining-requests")).toInt() }
        assertTrue(
            requests == requests.sortedDescending() && requests.first() - requests.last() in 1..2,
        ) { "$requests" }
        val tokens = hits.map { checkNotNull(it.header("x-ratelimit-remaining-tokens")).toInt() }
        // The first call's 16 come back with time, and none are added.
        assertTrue(tokens.all { it >= 984 }) { "$tokens" }
        // The ledger's writer keeps order, so a row for a hit would be before this one's.
        team.chat("cache-control" to "no-cache")
        await().atMost(WAIT).until { ledger.rows().size >= 2 }
        assertEquals(2, ledger.rows().size)
    }

    @Test
    fun `no-cache refreshes the stored answer`() {
        val team = cached()
        team.chat()
        team.awaitEntries()

        team.chat("cache-control" to "no-cache").isAnswer(2, "bypass")

        await().atMost(WAIT).until { "\"answer 2\"" in team.chat().body() }
        assertEquals(2, provider.calls.size)
    }

    @Test
    fun `no-store stores nothing, and with no-cache leaves the stored answer`() {
        val team = cached()

        team.chat("cache-control" to "no-store").isAnswer(1, "miss")
        team.chat().isAnswer(2, "miss")
        team.awaitEntries()

        team.chat("cache-control" to "no-cache, no-store").isAnswer(3, "bypass")
        team.chat("cache-control" to "no-store").isAnswer(2, "hit")
    }

    @Test
    fun `the client's lifetime is the entry's`() {
        val team = cached()

        team.chat("x-gateway-cache-ttl" to "1")
        team.awaitEntries()

        await().atMost(WAIT).until { team.entries() == 0 }
        team.chat().isAnswer(2, "miss")
    }

    @Test
    fun `an age limit younger than the entry is a miss`() {
        val team = cached()
        team.chat()
        team.awaitEntries()

        await().atMost(WAIT).until { checkNotNull(team.chat().header("age")).toInt() >= 2 }
        team.chat("cache-control" to "max-age=600").isAnswer(1, "hit")
        team.chat("cache-control" to "max-age=1").isAnswer(2, "miss")
    }

    @ParameterizedTest
    @ValueSource(strings = ["0", "86401", "1.5", "soon"])
    fun `a bad lifetime is a 400 whatever the team and the kind of chat`(ttl: String) {
        val bad = "x-gateway-cache-ttl" to ttl

        listOf(cached().chat(bad), cached(ttl = null).chat(bad), cached().chat(bad, body = STREAM)).forEach {
            assertEquals(400, it.statusCode())
            assertTrue(""""param":null,"code":"invalid_request"""" in it.body()) { it.body() }
            assertEquals(null, it.header("x-gateway-cache"))
        }
        assertTrue(provider.calls.isEmpty())
    }

    @Test
    fun `a stream and an embedding have no part in it`() {
        val team = cached()

        repeat(2) {
            val stream = team.chat(body = STREAM)
            assertTrue("[DONE]" in stream.body())
            assertEquals(null, stream.header("x-gateway-cache"))
        }
        val embedding = teams.send("POST", "/v1/embeddings", EMBEDDING, "Bearer ${team.key}")

        assertEquals(200, embedding.statusCode())
        assertEquals(null, embedding.header("x-gateway-cache"))
        assertEquals(2, provider.calls.size)
        assertEquals(0, cache.keys.size)
    }

    @Test
    fun `an error has no cache header and is not stored, nor is a cut answer`() {
        val team = cached()
        provider.answer = { ProviderResult.Failed(ProviderFailure.UpstreamError) }
        val failed = team.chat()
        provider.answer = {
            val whole = numbered()
            val cut =
                whole.copy(
                    choices =
                        whole.choices.map { choice ->
                            choice.copy(finishReason = FinishReason("length"))
                        },
                )
            ProviderResult.Completed(cut, FakeChatModelPort.USAGE)
        }
        val cut = team.chat()
        provider.answer = { ProviderResult.Completed(numbered(), FakeChatModelPort.USAGE) }

        assertEquals(502, failed.statusCode())
        assertEquals(null, failed.header("x-gateway-cache"))
        cut.isAnswer(2, "miss")
        team.chat().isAnswer(3, "miss")
    }

    @Test
    fun `a request that searches the web is a bypass and is not stored`() {
        val team = cached()
        val search = CHAT.dropLast(1) + ""","web_search_options":{}}"""

        team.chat(body = search).isAnswer(1, "bypass")
        team.chat(body = search).isAnswer(2, "bypass")

        assertEquals(0, team.entries())
    }

    @Test
    fun `an outage and an unreadable entry are each a miss with a normal answer`() {
        val team = cached()
        team.chat()
        team.awaitEntries()

        cache.available = false
        team.chat().isAnswer(2, "miss")
        cache.available = true
        cache.corrupt("canary".encodeToByteArray())
        team.chat().isAnswer(3, "miss")

        await().atMost(WAIT).until { team.chat().header("x-gateway-cache") == "hit" }
    }

    @Test
    fun `a cache turned off answers nothing from the next request on`() {
        val team = cached()
        team.chat()
        team.awaitEntries()

        teams.cache(team.id, null)

        team.chat().isAnswer(2, null)
    }

    private companion object {
        val WAIT: Duration = Duration.ofSeconds(5)
    }
}
