package io.github.pdroacordi.llmgateway.gateway.app.cache

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.github.pdroacordi.llmgateway.gateway.core.cache.CachedReply
import io.github.pdroacordi.llmgateway.gateway.core.chat.AssistantMessage
import io.github.pdroacordi.llmgateway.gateway.core.chat.BillingDetail
import io.github.pdroacordi.llmgateway.gateway.core.chat.ChatChoice
import io.github.pdroacordi.llmgateway.gateway.core.chat.ChatCompletion
import io.github.pdroacordi.llmgateway.gateway.core.chat.Deployment
import io.github.pdroacordi.llmgateway.gateway.core.chat.DeploymentId
import io.github.pdroacordi.llmgateway.gateway.core.chat.FinishReason
import io.github.pdroacordi.llmgateway.gateway.core.chat.ModelName
import io.github.pdroacordi.llmgateway.gateway.core.chat.ProviderId
import io.github.pdroacordi.llmgateway.gateway.core.chat.ServiceTier
import io.github.pdroacordi.llmgateway.gateway.core.chat.TokenCount
import io.github.pdroacordi.llmgateway.gateway.core.chat.Usage
import io.github.pdroacordi.llmgateway.gateway.core.json.JsonValue
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ArrayNode
import tools.jackson.databind.node.ObjectNode
import java.time.Instant
import kotlin.random.Random
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

class CachedReplyJsonTest {
    private val time = TestTimeSource()
    private val mapper = JsonMapper.builder().build()
    private val json = CachedReplyJson(mapper, time)
    private val log = ListAppender<ILoggingEvent>()
    private val logger = LoggerFactory.getLogger(CachedReplyJson::class.java) as Logger

    @BeforeEach
    fun listen() {
        log.start()
        logger.addAppender(log)
    }

    @AfterEach
    fun stopListening() {
        logger.detachAppender(log)
    }

    @Test
    fun `a stored reply comes back equal, number literals included`() {
        repeat(CASES) { seed ->
            val reply = Replies(Random(seed)).next()

            assertEquals(
                reply,
                json.decode(json.encode(reply)),
            ) { "seed $seed: ${json.encode(reply).decodeToString()}" }
        }
        assertEquals(0, log.list.size)
    }

    @Test
    fun `an entry cut anywhere is unreadable`() {
        val bytes = json.encode(Replies(Random(1)).next())

        assertEquals(true, bytes.size > 100)
        bytes.indices.forEach { assertNull(json.decode(bytes.copyOf(it))) { "cut at $it" } }
    }

    /** Every member of the format, by the path to its parent and its name. What an extras object holds is free. */
    private fun members(
        node: JsonNode,
        path: String = "",
    ): List<Pair<String, String>> =
        when (node) {
            is ObjectNode -> {
                node.properties().flatMap { (name, value) ->
                    val below = if (name in FREE) emptyList() else members(value, "$path/$name")
                    listOf(path to name) + below
                }
            }

            is ArrayNode -> {
                node.values().flatMapIndexed { index, value -> members(value, "$path/$index") }
            }

            else -> {
                emptyList()
            }
        }

    @Test
    fun `an entry with any member missing or of another type is unreadable`() {
        val entry = json.encode(FULL)
        val members = members(mapper.readTree(entry))

        assertEquals(25, members.size) { "$members" }
        members.forEach { (path, name) ->
            listOf<(ObjectNode) -> Unit>({ it.remove(name) }, { it.put(name, true) }, { it.put(name, 1.5) }).forEach {
                val tree = mapper.readTree(entry)
                it(tree.at(path) as ObjectNode)
                assertNull(json.decode(mapper.writeValueAsBytes(tree))) { "$path/$name in $tree" }
            }
        }
    }

    @Test
    fun `an entry whose values no domain type allows is unreadable`() {
        val entry = json.encode(FULL).decodeToString()
        assertEquals(FULL, json.decode(entry.encodeToByteArray()))

        listOf(
            """"model":"gpt-x"""" to """"model":" """",
            """"input":14""" to """"input":-1""",
            """"input":14""" to """"input":99999999999999999999""",
            """"cached":3""" to """"cached":-3""",
            """"tier":"priority"""" to """"tier":"No Tier"""",
            """"index":0""" to """"index":4294967296""",
        ).forEach { (from, to) ->
            assertEquals(true, from in entry) { from }
            assertNull(json.decode(entry.replaceFirst(from, to).encodeToByteArray())) { to }
        }
    }

    @Test
    fun `random bytes and other JSON are unreadable and never throw`() {
        val random = Random(7)
        repeat(CASES) { assertNull(json.decode(random.nextBytes(random.nextInt(200)))) }
        listOf("", "null", "[]", "{}", "1", "\"x\"", "{\"completion\":[]}", "[".repeat(100_000)).forEach {
            assertNull(json.decode(it.encodeToByteArray())) { it.take(20) }
        }
    }

    @Test
    fun `unreadable entries are one line a minute with their number and nothing of theirs`() {
        repeat(3) { json.decode("canary".encodeToByteArray()) }
        time += 59.seconds
        json.decode("canary".encodeToByteArray())
        assertEquals(
            listOf("WARN Unreadable cache entries: count=1"),
            log.list.map { "${it.level} ${it.formattedMessage}" },
        )

        time += 1.minutes
        json.decode("canary".encodeToByteArray())

        assertEquals("Unreadable cache entries: count=4", log.list.last().formattedMessage)
        assertEquals(2, log.list.size)
    }

    /** Seeded, so a failure names the case. */
    private class Replies(
        private val random: Random,
    ) {
        private fun text(): String = List(random.nextInt(12)) { ALPHABET.random(random) }.joinToString("")

        // Jackson reads no member name with half a pair, so no provider's reply brings one.
        private fun name(): String = text().filterNot(Char::isSurrogate)

        private fun number(): JsonValue.Number =
            JsonValue.Number(listOf("0", "-7", "1.0", "1.50", "1E+400", "12345678901234567890", "0.1").random(random))

        private fun value(depth: Int): JsonValue =
            when (random.nextInt(if (depth == 0) 4 else 6)) {
                0 -> JsonValue.Null
                1 -> JsonValue.Bool(random.nextBoolean())
                2 -> number()
                3 -> JsonValue.Text(text())
                4 -> JsonValue.Array(List(random.nextInt(4)) { value(depth - 1) })
                else -> extras(depth - 1)
            }

        private fun extras(depth: Int = 3): JsonValue.Object =
            JsonValue.Object(List(random.nextInt(4)) { name() to value(depth) }.toMap())

        private fun tokens() = TokenCount(random.nextLong(0, Long.MAX_VALUE))

        private fun <T> maybe(value: T): T? = value.takeIf { random.nextBoolean() }

        fun next(): CachedReply {
            val choices =
                List(random.nextInt(1, 4)) {
                    ChatChoice(it, AssistantMessage(maybe(text()), extras()), maybe(FinishReason(text())), extras())
                }
            val billing =
                BillingDetail(
                    tokens(),
                    maybe(tokens()),
                    tokens(),
                    ServiceTier.reported(listOf("flex", "?").random(random)),
                )
            return CachedReply(
                Deployment(DeploymentId(text()), ProviderId(text()), ModelName("m" + text())),
                ChatCompletion(text(), random.nextLong(), ModelName("m" + text()), choices, extras()),
                Usage(tokens(), tokens(), maybe(tokens()), extras = extras(), billing = billing),
                Instant.ofEpochMilli(random.nextLong(0, 4_000_000_000_000)),
            )
        }

        private companion object {
            // Quotes, escapes, controls, two and three bytes, a pair, and half of one.
            val ALPHABET =
                listOf("a", "Z", "\"", "\\", "\n", "\u0000", "\u00e9", "\u20ac", "\uD83D\uDE00", "\uD83D", " ")
        }
    }

    companion object {
        private const val CASES = 2_000
        private val FREE = setOf("extras", "message_extras")

        /** Every member holds something, so none can be left out unseen. */
        val FULL =
            CachedReply(
                Deployment(DeploymentId("openai"), ProviderId("openai"), ModelName("gpt-x")),
                ChatCompletion(
                    "chatcmpl-1",
                    1_793_750_400,
                    ModelName("gpt-x-2026-01-01"),
                    listOf(
                        ChatChoice(
                            0,
                            AssistantMessage("Hi \"there\"", JsonValue.Object(mapOf("refusal" to JsonValue.Null))),
                            FinishReason("stop"),
                            JsonValue.Object(mapOf("logprobs" to JsonValue.Null)),
                        ),
                    ),
                    JsonValue.Object(mapOf("service_tier" to JsonValue.Text("default"))),
                ),
                Usage(
                    TokenCount(14),
                    TokenCount(2),
                    TokenCount(3),
                    extras = JsonValue.Object(mapOf("detail" to JsonValue.Number("1.0"))),
                    billing =
                        BillingDetail(TokenCount(4), TokenCount(1), TokenCount(5), ServiceTier.reported("priority")),
                ),
                Instant.ofEpochMilli(1_798_416_000_123),
            )
    }
}
