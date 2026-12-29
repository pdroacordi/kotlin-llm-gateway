package io.github.pdroacordi.llmgateway.gateway.app.ratelimit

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

/** Two gateways on one Postgres and one Redis: this test's context, and one more it starts. */
@TestPropertySource(properties = ["llmgw.test.rate-limiter=redis", "llmgw.team-settings.refresh-interval=1s"])
class RateLimitAcrossGatewaysTest : PostgresBackedTest() {
    private val http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()

    private fun chatOn(
        gatewayPort: Int,
        key: String,
        body: String = MINIMAL,
    ): CompletableFuture<HttpResponse<String>> =
        http.sendAsync(
            HttpRequest
                .newBuilder(URI.create("http://127.0.0.1:$gatewayPort$ROUTE"))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer $key")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build(),
            HttpResponse.BodyHandlers.ofString(),
        )

    private fun key(team: String): String = createKey(team).get("key").stringValue()

    @Test
    fun `a limit is one limit over both gateways, and holds on the other within the interval`() {
        val team = createTeam()
        val key = key(team)
        // Known to the other gateway before the limit is set.
        assertEquals(200, chatOn(other, key).get().statusCode())

        setLimits(team, requests = 30)

        assertEquals("30", chatOn(port, key).get().header(LIMIT))
        await().atMost(Duration.ofSeconds(3)).until { chatOn(other, key).get().header(LIMIT) == "30" }
    }

    @Test
    fun `60 calls split over both on a limit of 30 give 30 answers`() {
        val team = createTeam()
        setLimits(team, requests = 30)
        val key = key(team)
        // A warm-up team's limit tells when the other has read the settings, without using this team's bucket.
        val marker = createTeam()
        setLimits(marker, requests = 1_000)
        val markerKey = key(marker)
        await().atMost(Duration.ofSeconds(3)).until { chatOn(other, markerKey).get().header(LIMIT) == "1000" }

        // One at a time: calls together can make Netty's allocator park, which BlockHound turns into a 500 (FND-07).
        val statuses = List(60) { chatOn(if (it % 2 == 0) port else other, key).get().statusCode() }

        val answered = statuses.count { it == 200 }
        // One request drains every 2 s.
        assertTrue(answered in 30..31) { "$answered of ${statuses.size}" }
        assertEquals(60 - answered, statuses.count { it == 429 })
    }

    @Test
    fun `tokens charged on one gateway refuse on the other`() {
        val team = createTeam()
        setLimits(team, requests = null, tokens = 1)
        val key = key(team)
        // Tells when the other has read the settings, without a call of this team there to charge.
        val marker = createTeam()
        setLimits(marker, requests = 1_000)
        val markerKey = key(marker)
        await().atMost(Duration.ofSeconds(3)).until { chatOn(other, markerKey).get().header(LIMIT) == "1000" }
        await().atMost(Duration.ofSeconds(3)).until { chatOn(port, key).get().statusCode() == 429 }

        val refused = chatOn(other, key).get()

        assertEquals(429, refused.statusCode())
        assertTrue(""""type":"tokens"""" in refused.body()) { refused.body() }
    }

    private fun HttpResponse<*>.header(name: String): String? = headers().firstValue(name).orElse(null)

    private companion object {
        const val LIMIT = "x-ratelimit-limit-requests"
        val DATABASE = SharedPostgres.database("rate_limit_gateways")

        private val OTHER: Lazy<ConfigurableApplicationContext> =
            lazy {
                isolatedGateway().run(
                    *replicaArguments(
                        DATABASE,
                        "--llmgw.test.rate-limiter=redis",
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
