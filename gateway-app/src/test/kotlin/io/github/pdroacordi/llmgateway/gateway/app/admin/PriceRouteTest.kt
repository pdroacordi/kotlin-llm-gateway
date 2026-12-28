package io.github.pdroacordi.llmgateway.gateway.app.admin

import io.github.pdroacordi.llmgateway.gateway.core.cost.InMemoryPriceStore
import io.github.pdroacordi.llmgateway.gateway.core.team.TestKeys
import org.awaitility.Awaitility.await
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
import org.springframework.http.HttpMethod
import org.springframework.http.MediaType
import org.springframework.test.context.TestPropertySource
import org.springframework.test.web.reactive.server.EntityExchangeResult
import org.springframework.test.web.reactive.server.WebTestClient
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.time.Duration
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger

/** COST-01 section 4, over a socket with the fake store. The prices are invented. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ExtendWith(OutputCaptureExtension::class)
@TestPropertySource(properties = ["logging.level.web=TRACE", "logging.level.io.github.pdroacordi.llmgateway=DEBUG"])
class PriceRouteTest(
    @LocalServerPort port: Int,
    @Autowired private val store: InMemoryPriceStore,
) {
    private val mapper = JsonMapper.builder().build()
    private val raw = WebTestClient.bindToServer().baseUrl("http://127.0.0.1:$port").build()
    private val admin = raw.mutate().defaultHeader("Authorization", TestKeys.ADMIN_BEARER).build()

    private fun post(body: String): WebTestClient.ResponseSpec =
        admin
            .post()
            .uri(PRICES)
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(body.encodeToByteArray())
            .exchange()

    private fun get(query: String = ""): WebTestClient.ResponseSpec = admin.get().uri("$PRICES$query").exchange()

    private fun WebTestClient.ResponseSpec.result(status: Int): EntityExchangeResult<ByteArray> =
        expectStatus()
            .isEqualTo(status)
            .expectBody()
            .returnResult()

    private fun WebTestClient.ResponseSpec.json(status: Int): JsonNode =
        mapper.readTree(checkNotNull(result(status).responseBody))

    private fun WebTestClient.ResponseSpec.error(
        status: Int,
        code: String,
        param: String? = null,
    ) {
        val error = json(status).get("error")

        assertEquals(code, error.get("code").stringValue())
        assertEquals(param, error.get("param").takeUnless { it.isNull }?.stringValue())
    }

    private fun uniqueModel(): String = "mock-model-${MODELS.incrementAndGet()}"

    /** [members] go beside the required ones, and win over them. */
    private fun body(
        members: Map<String, String> = emptyMap(),
        rates: Map<String, String> = emptyMap(),
    ): String {
        val usd = mapOf("input" to "\"1\"", "output" to "\"2\"") + rates
        val required = mapOf("provider" to "\"openai\"", "model" to "\"${uniqueModel()}\"", RATES to usd.json())
        return (required + members).json()
    }

    // An empty value drops the member.
    private fun Map<String, String>.json(): String =
        filterValues { it.isNotEmpty() }.entries.joinToString(",", "{", "}") { (name, value) -> "\"$name\":$value" }

    private fun add(
        model: String = uniqueModel(),
        vararg members: Pair<String, String>,
    ): JsonNode = post(body(mapOf("model" to "\"$model\"") + members)).json(201)

    private fun JsonNode.id(): String = get("id").stringValue()

    private fun inEffect(price: JsonNode): JsonNode =
        get("?limit=100")
            .json(200)
            .get("data")
            .values()
            .single { it.id() == price.id() }
            .get("in_effect")

    @Test
    fun `POST answers 201 with every member, rates in shortest form and no-store`() {
        val sent =
            """{"provider":"anthropic","model":"mock-claude","service_tier":"priority","above_input_tokens":100000,
            "effective_from":"2999-01-01T02:00:00+02:00","usd_per_million_tokens":{"input":"3","output":"15.00",
            "cache_read":"0.30","cache_write":"3.75","cache_write_long":"6"}}"""

        val result = post(sent).result(201)

        val price = mapper.readTree(checkNotNull(result.responseBody))
        assertEquals("no-store", result.responseHeaders.cacheControl)
        assertEquals(MediaType.APPLICATION_JSON, result.responseHeaders.contentType)
        assertEquals('7', price.id()[VERSION_INDEX])
        Instant.parse(price.get("created_at").stringValue())
        val expected =
            """{"id":"${price.id()}","provider":"anthropic","model":"mock-claude","service_tier":"priority",
            "above_input_tokens":100000,"effective_from":"2999-01-01T00:00:00Z","usd_per_million_tokens":{"input":"3",
            "output":"15","cache_read":"0.3","cache_write":"3.75","cache_write_long":"6"},
            "created_at":${price.get("created_at")},"in_effect":false}"""
        assertEquals(mapper.readTree(expected), price)
    }

    @Test
    fun `defaults are filled in, absent rates are null, and the price is in effect at once`() {
        val price = add()

        assertEquals("standard", price.get("service_tier").stringValue())
        assertEquals(0, price.get("above_input_tokens").intValue())
        assertEquals(price.get("created_at"), price.get("effective_from"))
        listOf("cache_read", "cache_write", "cache_write_long").forEach { name ->
            assertTrue(price.get(RATES).get(name).isNull) { name }
        }
        assertTrue(price.get("in_effect").booleanValue())
    }

    @Test
    fun `null means absent for effective_from and the optional rates`() {
        val nulls = mapOf("cache_read" to "null", "cache_write" to "null", "cache_write_long" to "null")

        post(body(mapOf("effective_from" to "null"), nulls)).result(201)
    }

    @Test
    fun `a rate of zero is a price`() {
        val price = post(body(rates = mapOf("output" to "\"0\""))).json(201)

        assertEquals("0", price.get(RATES).get("output").stringValue())
    }

    @Test
    fun `the largest accepted values pass`() {
        val model = "m".repeat(256)
        val members = mapOf("model" to "\"$model\"", "above_input_tokens" to "1000000000")

        val price = post(body(members, mapOf("input" to "\"999999.999999\""))).json(201)

        assertEquals("999999.999999", price.get(RATES).get("input").stringValue())
        assertEquals(1_000_000_000, price.get("above_input_tokens").intValue())
    }

    @ParameterizedTest
    @ValueSource(strings = ["", "null", "1", "\"\"", "\"OpenAI\"", "\"canary-value\""])
    fun `a provider with no adapter gives 400 with param provider`(value: String) {
        post(body(mapOf("provider" to value))).error(400, "invalid_request", "provider")
    }

    @Test
    fun `a provider with an adapter is accepted while it is disabled`() {
        post(body(mapOf("provider" to "\"anthropic\""))).result(201)
    }

    @ParameterizedTest
    @ValueSource(strings = ["", "null", "1", "\"\"", "\"a b\"", "\"caf\u00e9\"", "\"a\\n\""])
    fun `a bad model gives 400 with param model`(value: String) {
        post(body(mapOf("model" to value))).error(400, "invalid_request", "model")
    }

    @Test
    fun `a model of 257 characters gives 400`() {
        post(body(mapOf("model" to "\"${"m".repeat(257)}\""))).error(400, "invalid_request", "model")
    }

    @ParameterizedTest
    @ValueSource(strings = ["1", "null", "\"\"", "\"Priority\"", "\"a b\""])
    fun `a bad service_tier gives 400 with its param`(value: String) {
        post(body(mapOf("service_tier" to value))).error(400, "invalid_request", "service_tier")
    }

    @ParameterizedTest
    @CsvSource("openai, unrecognised", "anthropic, unrecognised", "openai, default")
    fun `a service_tier no call is billed at gives 400, and its value is not echoed`(
        provider: String,
        tier: String,
    ) {
        val refused = body(mapOf("provider" to "\"$provider\"", "service_tier" to "\"$tier\""))

        val error = post(refused).json(400).get("error")

        assertEquals("service_tier", error.get("param").stringValue())
        assertFalse(tier in error.get("message").stringValue()) { "$error" }
    }

    @Test
    fun `default is an alias of openai only`() {
        post(body(mapOf("provider" to "\"anthropic\"", "service_tier" to "\"default\""))).result(201)
    }

    @ParameterizedTest
    @ValueSource(strings = ["-1", "1000000001", "1.5", "1e3", "\"5\"", "null", "99999999999999999999"])
    fun `a bad above_input_tokens gives 400 with its param`(value: String) {
        post(body(mapOf("above_input_tokens" to value))).error(400, "invalid_request", "above_input_tokens")
    }

    @ParameterizedTest
    @ValueSource(strings = ["\"2020-01-01T00:00:00Z\"", "\"2999-01-01\"", "\"2999-01-01T00:00Z\"", "\"soon\"", "5"])
    fun `an effective_from that is past or not RFC 3339 gives 400 with its param`(value: String) {
        post(body(mapOf("effective_from" to value))).error(400, "invalid_request", "effective_from")
    }

    @ParameterizedTest
    @ValueSource(strings = ["", "null", "\"3\"", "[]"])
    fun `usd_per_million_tokens that is not an object gives 400 with its param`(value: String) {
        post(body(mapOf(RATES to value))).error(400, "invalid_request", RATES)
    }

    @ParameterizedTest
    @ValueSource(strings = ["input", "output", "cache_read", "cache_write", "cache_write_long"])
    fun `a rate that is not a plain decimal string gives 400 naming it`(name: String) {
        val texts = listOf("1e2", "-1", "+1", "0.1234567", "1000000", "").map { "\"$it\"" }
        (texts + listOf("3", "3.5", "true")).forEach { value ->
            post(body(rates = mapOf(name to value))).error(400, "invalid_request", "$RATES.$name")
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["input", "output"])
    fun `a required rate that is absent or null gives 400 naming it`(name: String) {
        listOf("", "null").forEach { value ->
            post(body(rates = mapOf(name to value))).error(400, "invalid_request", "$RATES.$name")
        }
    }

    @Test
    fun `an unknown member gives 400 at both levels, or a typo would be a missing rate`() {
        post(body(mapOf("currency" to "\"EUR\""))).error(400, "invalid_request")
        post(body(rates = mapOf("cached_read" to "\"1\""))).error(400, "invalid_request")
    }

    @Test
    fun `a body that is not a JSON object gives 400`() {
        post("[]").error(400, "invalid_body")
    }

    @Test
    fun `no refused value is in the body or the log`(output: CapturedOutput) {
        val members = listOf("provider", "model", "service_tier", "above_input_tokens", "effective_from", RATES)
        val refused = members.map { body(mapOf(it to "\"$CANARY\"")) } + body(rates = mapOf("input" to "\"$CANARY\""))

        val bodies = refused.map { checkNotNull(post(it).result(400).responseBody).decodeToString() }

        assertTrue(bodies.none { CANARY in it }) { bodies.toString() }
        assertTrue(PRICES in output.all) { "nothing was logged, so its absence proves nothing" }
        assertFalse(CANARY in output.all) { "a refused value in the log" }
    }

    @Test
    fun `the audit line holds the ID only`(output: CapturedOutput) {
        val model = uniqueModel()

        val price = add(model)

        val line = output.all.lines().single { "Price added" in it && price.id() in it }
        assertFalse(model in line) { line }
    }

    @Test
    fun `GET lists every row ascending by ID, in pages`() {
        // An ID sorts by its millisecond, so the rows need one each.
        val prices = List(3) { add().also { Thread.sleep(2) } }.map { it.id() }
        val before = "00000000-0000-0000-0000-000000000000"

        val first = get("?limit=2&after=${prices[0]}").json(200)
        val head = get("?limit=1&after=$before").json(200)

        assertEquals("list", first.get("object").stringValue())
        assertEquals(prices.drop(1), first.get("data").values().map { it.id() })
        assertEquals(prices[1], first.get("first_id").stringValue())
        assertEquals(prices[2], first.get("last_id").stringValue())
        assertFalse(first.get("has_more").booleanValue())
        assertTrue(head.get("has_more").booleanValue())
        assertEquals("no-store", get().result(200).responseHeaders.cacheControl)
    }

    @Test
    fun `a bad limit or after gives 400 with its param`() {
        get("?limit=101").error(400, "invalid_request", "limit")
        get("?after=x").error(400, "invalid_request", "after")
    }

    @Test
    fun `a later price turns in_effect of the first one false, and both stay`() {
        val model = uniqueModel()
        val first = add(model)
        assertTrue(inEffect(first).booleanValue())
        Thread.sleep(2)

        val second = add(model)

        assertFalse(inEffect(first).booleanValue())
        assertTrue(inEffect(second).booleanValue())
    }

    @Test
    fun `a scheduled price turns true with no other write`() {
        val start = Instant.now().plusSeconds(1)

        val price = add(members = arrayOf("effective_from" to "\"$start\""))

        assertFalse(price.get("in_effect").booleanValue())
        await().atMost(Duration.ofSeconds(5)).until { inEffect(price).booleanValue() }
        assertFalse(Instant.now().isBefore(start))
    }

    @ParameterizedTest
    @ValueSource(strings = ["PUT", "DELETE", "PATCH"])
    fun `any other method gives 405 with Allow`(method: String) {
        admin
            .method(HttpMethod.valueOf(method))
            .uri(PRICES)
            .exchange()
            .expectStatus()
            .isEqualTo(405)
            .expectHeader()
            .valueEquals("Allow", "GET, POST")
    }

    @Test
    fun `no key gives 401 missing_api_key and a team key 401 invalid_api_key, with no-store`() {
        val none =
            raw
                .get()
                .uri(PRICES)
                .exchange()
                .result(401)
        val team = raw.mutate().defaultHeader("Authorization", TestKeys.BEARER).build()

        assertEquals("no-store", none.responseHeaders.cacheControl)
        team
            .get()
            .uri(PRICES)
            .exchange()
            .error(401, "invalid_api_key")
        team
            .post()
            .uri(PRICES)
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(body().encodeToByteArray())
            .exchange()
            .error(401, "invalid_api_key")
    }

    @Test
    fun `an unavailable store gives 503 price_store_unavailable on both routes`() {
        store.available = false
        try {
            post(body()).error(503, "price_store_unavailable")
            get().error(503, "price_store_unavailable")
        } finally {
            store.available = true
        }
    }

    private companion object {
        const val PRICES = "/admin/v1/prices"
        const val RATES = "usd_per_million_tokens"
        const val CANARY = "Canary Value"

        // The version digit in the canonical 8-4-4-4-12 text.
        const val VERSION_INDEX = 14
        val MODELS = AtomicInteger()
    }
}
