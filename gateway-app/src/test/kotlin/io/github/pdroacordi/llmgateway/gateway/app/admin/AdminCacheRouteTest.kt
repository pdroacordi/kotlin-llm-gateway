package io.github.pdroacordi.llmgateway.gateway.app.admin

import io.github.pdroacordi.llmgateway.gateway.app.ratelimit.LimitedTeams
import io.github.pdroacordi.llmgateway.gateway.app.ratelimit.LimitedTeams.Companion.header
import io.github.pdroacordi.llmgateway.gateway.core.cache.CacheKey
import io.github.pdroacordi.llmgateway.gateway.core.cache.CacheTtl
import io.github.pdroacordi.llmgateway.gateway.core.cache.InMemoryResponseCache
import io.github.pdroacordi.llmgateway.gateway.core.team.InMemoryTeamStore
import io.github.pdroacordi.llmgateway.gateway.core.team.TeamId
import io.github.pdroacordi.llmgateway.gateway.core.team.TeamSettingsBook
import io.github.pdroacordi.llmgateway.gateway.core.team.TestKeys
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.boot.test.web.server.LocalServerPort
import tools.jackson.databind.json.JsonMapper
import java.net.http.HttpResponse
import kotlin.uuid.Uuid

/** `PUT /admin/v1/teams/{teamId}/cache` and `DELETE .../cache/entries` (CACHE-01 section 4). */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ExtendWith(OutputCaptureExtension::class)
class AdminCacheRouteTest(
    @LocalServerPort port: Int,
    @Autowired private val store: InMemoryTeamStore,
    @Autowired private val book: TeamSettingsBook,
    @Autowired private val cache: InMemoryResponseCache,
) {
    private val mapper = JsonMapper.builder().build()
    private val teams = LimitedTeams(port)
    private val team = teams.team().id
    private val id = TeamId(Uuid.parse(team))

    @AfterEach
    fun recover() {
        store.available = true
        cache.available = true
        cache.clear()
    }

    private fun admin(
        method: String,
        path: String,
        body: String = "",
    ): HttpResponse<String> = teams.send(method, "$TEAMS$path", body, TestKeys.ADMIN_BEARER)

    private fun put(
        body: String,
        of: String = team,
    ): HttpResponse<String> = admin("PUT", "/$of/cache", body)

    private fun delete(of: String = team): HttpResponse<String> = admin("DELETE", "/$of/cache/entries")

    private fun HttpResponse<String>.assertError(
        status: Int,
        code: String,
        param: String? = null,
    ) {
        assertEquals(status, statusCode()) { body() }
        val error = mapper.readTree(body()).get("error")
        assertEquals(code, error.get("code").stringValue())
        assertEquals(param, error.get("param").takeUnless { it.isNull }?.stringValue())
    }

    private fun entry(
        team: TeamId,
        name: String,
    ) {
        runBlocking { cache.store(CacheKey(team, name), byteArrayOf(1), CacheTtl(60)) }
    }

    @Test
    fun `a lifetime is stored, shown, logged and in use at once, and null turns the cache off`(
        output: CapturedOutput,
    ) {
        assertTrue(
            mapper
                .readTree(admin("GET", "").body())
                .get("data")
                .values()
                .all { it.has("response_cache") },
        )

        val on = put("""{"ttl_seconds":3600}""")

        assertEquals(200, on.statusCode())
        val shown = mapper.readTree(on.body())
        assertEquals("""{"ttl_seconds":3600}""", shown.get("response_cache").toString())
        assertEquals(CacheTtl(3600), book.cacheTtl(id))
        assertTrue("Team cache set: team=$team ttlSeconds=3600" in output.all)
        val listed = mapper.readTree(admin("GET", "?limit=100").body()).get("data").values()
        assertEquals(shown, listed.single { it.get("id").stringValue() == team })

        val off = put("""{"ttl_seconds":null}""")

        assertTrue(mapper.readTree(off.body()).get("response_cache").isNull)
        assertEquals(null, book.cacheTtl(id))
        assertTrue("Team cache set: team=$team ttlSeconds=null" in output.all)
    }

    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = [
            """{}|ttl_seconds""",
            """{"ttl_seconds":0}|ttl_seconds""",
            """{"ttl_seconds":-1}|ttl_seconds""",
            """{"ttl_seconds":86401}|ttl_seconds""",
            """{"ttl_seconds":99999999999999999999}|ttl_seconds""",
            """{"ttl_seconds":1.0}|ttl_seconds""",
            """{"ttl_seconds":"60"}|ttl_seconds""",
            """{"ttl_seconds":false}|ttl_seconds""",
            """{"ttl_seconds":60,"canary":1}|""",
        ],
    )
    fun `a missing, mistyped or unknown member gives 400 and changes nothing`(
        body: String,
        param: String?,
    ) {
        put("""{"ttl_seconds":5}""")

        put(body).assertError(400, "invalid_request", param)

        assertEquals(CacheTtl(5), book.cacheTtl(id))
    }

    @Test
    fun `a team that does not exist gives 404, an outage 503 and another method 405`() {
        put("""{"ttl_seconds":5}""", UNKNOWN).assertError(404, "team_not_found")
        put("""{"ttl_seconds":5}""", "not-a-uuid").assertError(404, "team_not_found")
        val get = admin("GET", "/$team/cache")
        assertEquals(405, get.statusCode())
        assertEquals("PUT", get.header("allow"))
        store.available = false

        put("""{"ttl_seconds":5}""").assertError(503, "team_store_unavailable")
    }

    @Test
    fun `deleting takes the team's entries and no other's, with the team store down`(output: CapturedOutput) {
        val other = TeamId(Uuid.random())
        entry(id, "a")
        entry(id, "b")
        entry(other, "a")
        store.available = false

        val deleted = delete()

        assertEquals(200, deleted.statusCode())
        assertEquals("""{"deleted":2}""", deleted.body())
        assertEquals(setOf(CacheKey(other, "a")), cache.keys)
        assertEquals("""{"deleted":0}""", delete().body())
        assertTrue("Team cache entries deleted: team=$team deleted=2" in output.all)
    }

    @Test
    fun `deleting for an unknown team is 0, for no team 404, in an outage 503, and another method 405`() {
        assertEquals("""{"deleted":0}""", delete(UNKNOWN).body())
        delete("not-a-uuid").assertError(404, "team_not_found")
        val get = admin("GET", "/$team/cache/entries")
        assertEquals(405, get.statusCode())
        assertEquals("DELETE", get.header("allow"))
        cache.available = false

        delete().assertError(503, "response_cache_unavailable")
    }

    @Test
    fun `a team's key cannot delete`() {
        assertEquals(401, teams.send("DELETE", "$TEAMS/$team/cache/entries", "", TestKeys.BEARER).statusCode())
    }

    private companion object {
        const val TEAMS = "/admin/v1/teams"
        const val UNKNOWN = "01900000-0000-7000-8000-0000000000ff"
    }
}
