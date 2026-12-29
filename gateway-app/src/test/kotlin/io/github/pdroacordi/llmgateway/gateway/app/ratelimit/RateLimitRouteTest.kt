package io.github.pdroacordi.llmgateway.gateway.app.ratelimit

import io.github.pdroacordi.llmgateway.gateway.app.chat.FakeChatModelPort
import io.github.pdroacordi.llmgateway.gateway.app.embedding.FakeEmbeddingModelPort
import io.github.pdroacordi.llmgateway.gateway.app.ratelimit.LimitedTeams.Companion.CHAT
import io.github.pdroacordi.llmgateway.gateway.app.ratelimit.LimitedTeams.Companion.CHAT_PATH
import io.github.pdroacordi.llmgateway.gateway.app.ratelimit.LimitedTeams.Companion.EMBEDDING
import io.github.pdroacordi.llmgateway.gateway.app.ratelimit.LimitedTeams.Companion.STREAM
import io.github.pdroacordi.llmgateway.gateway.app.ratelimit.LimitedTeams.Companion.header
import io.github.pdroacordi.llmgateway.gateway.app.ratelimit.LimitedTeams.Companion.limitHeaders
import io.github.pdroacordi.llmgateway.gateway.core.chat.ProviderResult
import io.github.pdroacordi.llmgateway.gateway.core.error.ProviderFailure
import io.github.pdroacordi.llmgateway.gateway.core.ratelimit.InMemoryRateLimiter
import io.github.pdroacordi.llmgateway.gateway.core.ratelimit.TeamLimits
import io.github.pdroacordi.llmgateway.gateway.core.ratelimit.TokensPerMinute
import io.github.pdroacordi.llmgateway.gateway.core.team.TeamId
import io.github.pdroacordi.llmgateway.gateway.core.team.TestKeys
import kotlinx.coroutines.reactor.awaitSingle
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.annotation.Import
import reactor.core.publisher.Mono
import reactor.core.scheduler.Schedulers
import tools.jackson.databind.json.JsonMapper
import java.net.http.HttpResponse
import java.util.concurrent.ConcurrentHashMap
import kotlin.uuid.Uuid

/** The filter over a socket, on the fake limiter. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(FakeChatModelPort.Wiring::class, FakeEmbeddingModelPort.Wiring::class)
@ExtendWith(OutputCaptureExtension::class)
class RateLimitRouteTest(
    @LocalServerPort port: Int,
    @Autowired private val chats: FakeChatModelPort,
    @Autowired private val embeddings: FakeEmbeddingModelPort,
    @Autowired private val limiter: InMemoryRateLimiter,
) {
    private val teams = LimitedTeams(port)
    private val mapper = JsonMapper.builder().build()

    @BeforeEach
    fun reset() {
        chats.reset()
        embeddings.reset()
    }

    @AfterEach
    fun recover() {
        limiter.available = true
        limiter.beforeAdmission = {}
    }

    private fun HttpResponse<String>.code(): String =
        mapper
            .readTree(body())
            .get("error")
            .get("code")
            .stringValue()

    @Test
    fun `a call over the limit is the row of the spec, and reaches no provider`(output: CapturedOutput) {
        val team = teams.team(requests = 2)
        val passed = List(2) { teams.chat(team.key) }
        chats.reset()

        val refused = teams.chat(team.key)

        assertEquals(listOf(200, 200), passed.map { it.statusCode() })
        assertEquals(listOf("1", "0"), passed.map { it.header("x-ratelimit-remaining-requests") })
        assertEquals(429, refused.statusCode())
        assertEquals(
            """{"error":{"message":"Your team reached its limit of requests per minute; retry later.",""" +
                """"type":"requests","param":null,"code":"rate_limit_exceeded"}}""",
            refused.body(),
        )
        // One request drains in 30 s, less what this test has taken.
        assertTrue(checkNotNull(refused.header("retry-after")).toInt() in 25..30) { refused.headers().toString() }
        assertTrue(checkNotNull(refused.header("retry-after-ms")).toInt() in 25_000..30_000)
        assertEquals("2", refused.header("x-ratelimit-limit-requests"))
        assertEquals("0", refused.header("x-ratelimit-remaining-requests"))
        assertEquals(3, refused.limitHeaders().size)
        assertTrue(chats.calls.isEmpty())
        assertFalse(output.all.lines().any { " WARN " in it && "429" in it }) { output.all }
    }

    @Test
    fun `an owed token refuses with type tokens`() {
        val team = teams.team(tokens = 10)
        teams.chat(team.key)
        limiter.settle(TeamId(Uuid.parse(team.id)), TeamLimits(null, TokensPerMinute(10)), 20)

        val refused = teams.chat(team.key)

        assertEquals(429, refused.statusCode())
        assertTrue(""""type":"tokens"""" in refused.body()) { refused.body() }
        assertEquals("0", refused.header("x-ratelimit-remaining-tokens"))
        assertEquals(3, refused.limitHeaders().size)
    }

    @Test
    fun `a refused team's body is not read`() {
        val team = teams.team(requests = 1)
        assertEquals(400, teams.chat(team.key, "not json").statusCode())

        assertEquals(429, teams.chat(team.key, "not json").statusCode())
    }

    @Test
    fun `two keys of a team share a bucket, and another team has its own`() {
        val team = teams.team(requests = 1)
        val other = teams.team(requests = 1)
        val second = teams.key(team.id)
        assertEquals(200, teams.chat(team.key).statusCode())

        assertEquals(429, teams.chat(second).statusCode())
        assertEquals(200, teams.chat(other.key).statusCode())
    }

    @Test
    fun `chat, stream, embeddings and an unknown path count, and a 429 does not`() {
        val team = teams.team(requests = 5)
        val calls =
            listOf(
                teams.chat(team.key),
                teams.chat(team.key, STREAM),
                teams.send("POST", "/v1/embeddings", EMBEDDING, "Bearer ${team.key}"),
                teams.send("GET", "/v1/nope", authorization = "Bearer ${team.key}"),
                teams.chat(team.key, "{}"),
            )

        assertEquals(listOf(200, 200, 200, 404, 400), calls.map { it.statusCode() })
        assertEquals(listOf("4", "3", "2", "1", "0"), calls.map { it.header("x-ratelimit-remaining-requests") })
        val refusals = List(3) { teams.chat(team.key) }
        assertEquals(setOf(429), refusals.map { it.statusCode() }.toSet())
        // Each wait is shorter than the one before it: no refusal added a request.
        val waits = refusals.map { checkNotNull(it.header("retry-after-ms")).toInt() }
        assertTrue(waits.zipWithNext().all { (first, next) -> next <= first }) { waits.toString() }
    }

    @Test
    fun `a provider's 429 keeps its own code beside our headers`() {
        val team = teams.team(requests = 5)
        chats.answer = { ProviderResult.Failed(ProviderFailure.UpstreamRateLimited(null)) }

        val reply = teams.chat(team.key)

        assertEquals(429, reply.statusCode())
        assertEquals("upstream_rate_limited", reply.code())
        assertEquals("4", reply.header("x-ratelimit-remaining-requests"))
    }

    @Test
    fun `with no answer from the limiter the call goes on with no limit header`() {
        val team = teams.team(requests = 1, tokens = 1)
        limiter.available = false

        val replies = List(3) { teams.chat(team.key) }

        assertEquals(setOf(200), replies.map { it.statusCode() }.toSet())
        assertTrue(replies.all { it.limitHeaders().isEmpty() })
    }

    @Test
    fun `a team with no limit asks the limiter nothing and gets no limit header`() {
        val team = teams.team()
        val before = limiter.admissions

        val reply = teams.chat(team.key)

        assertEquals(200, reply.statusCode())
        assertTrue(reply.limitHeaders().isEmpty())
        assertEquals(before, limiter.admissions)
    }

    @Test
    fun `admin, health and a refused key are not limited`() {
        val before = limiter.admissions
        val replies =
            listOf(
                teams.send("GET", "/admin/v1/teams", authorization = TestKeys.ADMIN_BEARER),
                teams.send("GET", "/actuator/health"),
                teams.send("POST", CHAT_PATH, CHAT, "Bearer nobody"),
            )

        assertEquals(listOf(200, 200, 401), replies.map { it.statusCode() })
        assertTrue(replies.all { it.limitHeaders().isEmpty() })
        assertEquals(before, limiter.admissions)
    }

    @Test
    fun `a raised limit gives room at once`() {
        val team = teams.team(requests = 1)
        teams.chat(team.key)
        assertEquals(429, teams.chat(team.key).statusCode())

        teams.limit(team.id, 10, null)

        assertEquals(200, teams.chat(team.key).statusCode())
    }

    @Test
    fun `after the limiter's hop a body is parsed on a thread that BlockHound watches`() {
        val team = teams.team(requests = 100)
        val hopped = ConcurrentHashMap.newKeySet<String>()
        val parsed = ConcurrentHashMap.newKeySet<String>()
        limiter.beforeAdmission = {
            Mono.just(1).publishOn(Schedulers.parallel()).awaitSingle()
            hopped += Thread.currentThread().name
        }
        chats.answer = {
            parsed += Thread.currentThread().name
            ProviderResult.Completed(FakeChatModelPort.completion(it), FakeChatModelPort.USAGE)
        }

        repeat(20) { teams.chat(team.key) }

        assertTrue(parsed.isNotEmpty())
        // Not all: a value that is there before the wait begins needs no hop.
        assertTrue(hopped.any { it.startsWith("parallel-") }) { hopped.toString() }
        // A body that has already arrived is delivered where it is asked for, so parsing can follow the hop (claim U6).
        assertTrue(parsed.all { it.startsWith("webflux-http-") || it.startsWith("parallel-") }) { parsed.toString() }
    }
}
