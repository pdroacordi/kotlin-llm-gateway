package io.github.pdroacordi.llmgateway.gateway.app.admin

import io.github.pdroacordi.llmgateway.gateway.core.ratelimit.RequestsPerMinute
import io.github.pdroacordi.llmgateway.gateway.core.ratelimit.TeamLimits
import io.github.pdroacordi.llmgateway.gateway.core.ratelimit.TokensPerMinute
import io.github.pdroacordi.llmgateway.gateway.core.team.InMemoryTeamStore
import io.github.pdroacordi.llmgateway.gateway.core.team.TeamSettingsBook
import io.github.pdroacordi.llmgateway.gateway.core.team.TestKeys
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.http.MediaType
import org.springframework.test.web.reactive.server.WebTestClient
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

/** `PUT /admin/v1/teams/{teamId}/limits` (RL-01 section 4). */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ExtendWith(OutputCaptureExtension::class)
class AdminLimitsRouteTest(
    @LocalServerPort port: Int,
    @Autowired private val store: InMemoryTeamStore,
    @Autowired private val book: TeamSettingsBook,
) {
    private val mapper = JsonMapper.builder().build()
    private val admin =
        WebTestClient
            .bindToServer()
            .baseUrl("http://127.0.0.1:$port")
            .defaultHeader("Authorization", TestKeys.ADMIN_BEARER)
            .build()

    @AfterEach
    fun recover() {
        store.available = true
        put(limits("null", "null"))
    }

    private fun limits(
        requests: String,
        tokens: String,
    ): String = """{"requests_per_minute":$requests,"tokens_per_minute":$tokens}"""

    private fun put(
        body: String,
        team: String = TestKeys.TEAM_ID.toString(),
    ): WebTestClient.ResponseSpec =
        admin
            .put()
            .uri("$TEAMS/$team/limits")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(body.encodeToByteArray())
            .exchange()

    private fun WebTestClient.ResponseSpec.json(status: Int): JsonNode =
        mapper.readTree(
            expectStatus()
                .isEqualTo(status)
                .expectBody()
                .returnResult()
                .responseBody,
        )

    private fun WebTestClient.ResponseSpec.error(
        status: Int,
        code: String,
        param: String? = null,
    ) {
        val error = json(status).get("error")

        assertEquals(code, error.get("code").stringValue())
        assertEquals(param, error.get("param").takeUnless { it.isNull }?.stringValue())
    }

    private fun inUse(): TeamLimits = book.limits(TestKeys.TEAM_ID)

    @Test
    fun `both limits are stored, shown, logged and in use at once`(output: CapturedOutput) {
        val team = put(limits("600", "1000000000")).json(200)

        assertEquals(setOf("id", "name", "created_at", "rate_limits", "response_cache"), team.propertyNames().toSet())
        assertEquals(limits("600", "1000000000"), team.get("rate_limits").toString())
        assertEquals(TeamLimits(RequestsPerMinute(600), TokensPerMinute(1_000_000_000)), inUse())
        val listed =
            admin
                .get()
                .uri(TEAMS)
                .exchange()
                .json(200)
                .get("data")
                .values()
                .single { it.get("id").stringValue() == TestKeys.TEAM_ID.toString() }
        assertEquals(team, listed)
        assertTrue("Team limits set: team=${TestKeys.TEAM_ID} requests=600 tokens=1000000000" in output.all)
    }

    @Test
    fun `null clears a limit`() {
        put(limits("600", "5")).json(200)

        val team = put(limits("null", "5")).json(200)

        assertEquals(limits("null", "5"), team.get("rate_limits").toString())
        assertEquals(TeamLimits(null, TokensPerMinute(5)), inUse())
        put(limits("null", "null")).json(200)
        assertEquals(TeamLimits.NONE, inUse())
    }

    @ParameterizedTest
    @ValueSource(strings = ["0", "-1", "1.5", "1.0", "\"600\"", "true", "1000001", "99999999999999999999", "[]"])
    fun `a bad request limit gives 400 with its param, and stores nothing`(value: String) {
        put(limits(value, "5")).error(400, "invalid_request", "requests_per_minute")

        assertEquals(TeamLimits.NONE, inUse())
    }

    @ParameterizedTest
    @ValueSource(strings = ["0", "-1", "1.5", "\"600\"", "1000000001", "99999999999999999999", "{}"])
    fun `a bad token limit gives 400 with its param`(value: String) {
        put(limits("5", value)).error(400, "invalid_request", "tokens_per_minute")
    }

    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = [
            """{"tokens_per_minute":5}|requests_per_minute""",
            """{"requests_per_minute":5}|tokens_per_minute""",
            """{}|requests_per_minute""",
            """{"requests_per_minute":5,"tokens_per_minute":5,"canary":1}|""",
        ],
    )
    fun `a missing or an unknown member gives 400`(
        body: String,
        param: String?,
    ) {
        put(body).error(400, "invalid_request", param)
    }

    @Test
    fun `a team that does not exist, or whose ID is no UUID, gives 404`() {
        put(limits("5", "5"), "01900000-0000-7000-8000-0000000000ff").error(404, "team_not_found")
        put(limits("5", "5"), "not-a-uuid").error(404, "team_not_found")
    }

    @Test
    fun `an outage gives 503 and the last limits hold`() {
        put(limits("600", "null")).json(200)
        store.available = false

        put(limits("5", "null")).error(503, "team_store_unavailable")

        assertEquals(TeamLimits(RequestsPerMinute(600), null), inUse())
    }

    @Test
    fun `another method gives 405 with allow PUT`() {
        val headers =
            admin
                .get()
                .uri("$TEAMS/${TestKeys.TEAM_ID}/limits")
                .exchange()
                .expectStatus()
                .isEqualTo(405)
                .expectBody()
                .returnResult()
                .responseHeaders

        assertEquals("PUT", headers.getFirst("allow"))
        assertFalse(headers.containsHeader("x-ratelimit-limit-requests"))
    }

    private companion object {
        const val TEAMS = "/admin/v1/teams"
    }
}
