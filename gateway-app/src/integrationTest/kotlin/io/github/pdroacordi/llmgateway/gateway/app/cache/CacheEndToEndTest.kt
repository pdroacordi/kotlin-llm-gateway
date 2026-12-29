package io.github.pdroacordi.llmgateway.gateway.app.cache

import io.github.pdroacordi.llmgateway.gateway.app.admin.replicaArguments
import io.github.pdroacordi.llmgateway.gateway.app.auth.PostgresBackedTest
import io.github.pdroacordi.llmgateway.gateway.app.isolatedGateway
import io.github.pdroacordi.llmgateway.testsupport.SharedMockProvider
import io.github.pdroacordi.llmgateway.testsupport.SharedPostgres
import io.github.pdroacordi.llmgateway.testsupport.SharedRedis
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.context.TestPropertySource
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.CompletableFuture

/** Both adapters, Redis and Postgres, through this test's gateway and one more it starts on the same stores. */
@TestPropertySource(
    properties = [
        "llmgw.test.response-cache=redis",
        "llmgw.team-settings.refresh-interval=1s",
        "llmgw.providers.anthropic.enabled=true",
    ],
)
class CacheEndToEndTest : PostgresBackedTest() {
    private val http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()

    private class Client(
        val team: String,
        val key: String,
    )

    private fun client(ttl: Int? = 3600): Client {
        val team = createTeam()
        ttl?.let { setCache(team, it) }
        return Client(team, createKey(team).get("key").stringValue())
    }

    private fun ask(
        client: Client,
        body: String = MINIMAL,
        gateway: Int = port,
    ): CompletableFuture<HttpResponse<String>> =
        http.sendAsync(
            HttpRequest
                .newBuilder(URI.create("http://127.0.0.1:$gateway$ROUTE"))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer ${client.key}")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build(),
            HttpResponse.BodyHandlers.ofString(),
        )

    private fun HttpResponse<*>.header(name: String): String? = headers().firstValue(name).orElse(null)

    private fun HttpResponse<*>.cache(): String? = header("x-gateway-cache")

    private fun entries(client: Client): List<String> =
        SharedRedis.container
            .execInContainer("redis-cli", "--raw", "KEYS", "llmgw:cache:*{${client.team}}*")
            .stdout
            .lines()
            .filter(String::isNotBlank)

    private fun awaitEntry(client: Client) {
        await().atMost(WAIT).until { entries(client).size == 1 }
    }

    /** A miss, then a hit that is the same bytes and that the provider never saw. */
    private fun assertCached(body: String): String {
        val client = client()

        val first = ask(client, body).get()
        assertEquals(200, first.statusCode()) { first.body() }
        assertEquals("miss", first.cache())
        awaitEntry(client)
        val second = ask(client, body).get()

        assertEquals("hit", second.cache())
        assertEquals(first.body(), second.body())
        assertEquals("0", second.header("x-gateway-cost-usd"))
        assertEquals(first.header("x-gateway-deployment"), second.header("x-gateway-deployment"))
        assertEquals(1, journalOf(checkNotNull(first.header("x-request-id"))).size)
        assertEquals(0, journalOf(checkNotNull(second.header("x-request-id"))).size)
        return second.body()
    }

    @Test
    fun `an answer of each adapter is served again byte for byte`() {
        assertCached(MINIMAL)
        assertCached(CLAUDE)
    }

    @Test
    fun `tool calls of each adapter are served again`() {
        scenario(TOOL_CALL)
        scenario(TOOL_CALL, "mock-claude")

        listOf(MINIMAL, CLAUDE).forEach { assertTrue("get_weather" in assertCached(it)) }
    }

    @Test
    fun `thinking blocks are served again`() {
        scenario(
            """{"otherwise":{"content":{"mode":"fixed","text":"Hi","thinking":[{"signature":"sig-1"}]}}}""",
            "mock-claude",
        )

        assertTrue("sig-1" in assertCached(CLAUDE))
    }

    @Test
    fun `an answer stored through one gateway is a hit on the other`() {
        val client = client()
        // The other gateway gives this answer only if it read what this one stored: the provider's is another by then.
        scenario("""{"otherwise":{"content":{"mode":"fixed","text":"first"}}}""")
        ask(client).get()
        awaitEntry(client)
        scenario("""{"otherwise":{"content":{"mode":"fixed","text":"second"}}}""")
        awaitKnownToOther()

        val hit = ask(client, gateway = other).get()

        assertEquals("hit", hit.cache()) { hit.body() }
        assertTrue("\"first\"" in hit.body()) { hit.body() }
        assertEquals(0, journalOf(checkNotNull(hit.header("x-request-id"))).size)
    }

    @Test
    fun `off is off at once here and within the interval on the other`() {
        val client = client()
        ask(client).get()
        awaitEntry(client)
        await().atMost(WAIT).until { ask(client, gateway = other).get().cache() == "hit" }

        setCache(client.team, null)

        assertEquals(null, ask(client).get().cache())
        await().atMost(Duration.ofSeconds(3)).until { ask(client, gateway = other).get().cache() == null }
        assertEquals(1, entries(client).size)
        assertEquals(1, deleteCacheEntries(client.team))
        assertEquals(0, entries(client).size)
    }

    @Test
    fun `two teams with the same request do not share an answer, and deleting one's entries keeps the other's`() {
        val one = client()
        val two = client()
        ask(one).get()
        awaitEntry(one)

        assertEquals("miss", ask(two).get().cache())
        awaitEntry(two)
        assertEquals(1, deleteCacheEntries(one.team))

        assertEquals("hit", ask(two).get().cache())
        assertEquals("miss", ask(one).get().cache())
    }

    /** Asks, and once the provider has the call does [meanwhile]; the answer comes after it. */
    private fun whileAsking(
        client: Client,
        meanwhile: () -> Unit,
    ) {
        scenario("""{"otherwise":{"latency":{"ttftMs":1500}}}""")
        val answer = ask(client)
        val waiting = answer.copy()
        Thread.sleep(500)
        meanwhile()
        assertTrue(!waiting.isDone) { "the answer came before the work meant to precede it" }
        assertEquals("miss", answer.get().cache())
    }

    // Why the order is turn off, wait, delete: a call under way during a delete stores its answer after it.
    @Test
    fun `a call under way during a delete is stored after it, unless the cache was turned off first`() {
        val on = client()
        whileAsking(on) { deleteCacheEntries(on.team) }
        awaitEntry(on)

        val off = client()
        whileAsking(off) {
            setCache(off.team, null)
            deleteCacheEntries(off.team)
        }
        // The writer keeps order: once a later answer is stored, one that is absent never comes.
        val later = client()
        scenario("""{"otherwise":{}}""")
        ask(later).get()
        awaitEntry(later)
        assertEquals(emptyList<String>(), entries(off))
    }

    /** Until the other gateway has read the settings, which a team made for it tells. */
    private fun awaitKnownToOther() {
        val marker = client()
        await().atMost(WAIT).until { ask(marker, gateway = other).get().cache() != null }
    }

    private companion object {
        val WAIT: Duration = Duration.ofSeconds(5)
        const val CLAUDE = """{"model":"mock-claude","messages":[{"role":"user","content":"Hi"}]}"""
        const val TOOL_CALL =
            """{"otherwise":{"content":{"mode":"fixed","text":"","toolCalls":[
            {"id":"call_1","name":"get_weather","input":{"city":"Paris"}}]}}}"""
        val DATABASE = SharedPostgres.database("response_cache")

        private val OTHER: Lazy<ConfigurableApplicationContext> =
            lazy {
                isolatedGateway().run(
                    *replicaArguments(
                        DATABASE,
                        "--llmgw.test.response-cache=redis",
                        "--llmgw.team-settings.refresh-interval=1s",
                        "--llmgw.redis.uri=${SharedRedis.uri}",
                        "--llmgw.providers.openai.base-url=${SharedMockProvider.baseUrl}/v1",
                    ),
                )
            }

        val other: Int get() = checkNotNull(OTHER.value.environment.getProperty("local.server.port")).toInt()

        @JvmStatic
        @DynamicPropertySource
        fun stores(registry: DynamicPropertyRegistry) {
            register(registry, DATABASE)
            registry.add("llmgw.redis.uri") { SharedRedis.uri }
        }

        @JvmStatic
        @AfterAll
        fun stop() {
            if (OTHER.isInitialized()) OTHER.value.close()
        }
    }
}
