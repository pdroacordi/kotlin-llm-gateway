package io.github.pdroacordi.llmgateway.gateway.core.cache

import io.github.pdroacordi.llmgateway.gateway.core.cache.ChatRequests.Companion.obj
import io.github.pdroacordi.llmgateway.gateway.core.chat.ChatCall
import io.github.pdroacordi.llmgateway.gateway.core.chat.ChatMessage
import io.github.pdroacordi.llmgateway.gateway.core.chat.ChatRequest
import io.github.pdroacordi.llmgateway.gateway.core.chat.ContentPart
import io.github.pdroacordi.llmgateway.gateway.core.chat.Deployment
import io.github.pdroacordi.llmgateway.gateway.core.chat.DeploymentId
import io.github.pdroacordi.llmgateway.gateway.core.chat.MessageContent
import io.github.pdroacordi.llmgateway.gateway.core.chat.ModelName
import io.github.pdroacordi.llmgateway.gateway.core.chat.ProviderId
import io.github.pdroacordi.llmgateway.gateway.core.chat.Role
import io.github.pdroacordi.llmgateway.gateway.core.chat.StreamOptions
import io.github.pdroacordi.llmgateway.gateway.core.json.JsonValue
import io.github.pdroacordi.llmgateway.gateway.core.request.RequestId
import io.github.pdroacordi.llmgateway.gateway.core.team.TeamId
import io.github.pdroacordi.llmgateway.gateway.core.team.TestKeys
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import kotlin.random.Random
import kotlin.uuid.Uuid

class CacheKeysTest {
    private val keys = CacheKeys(TestKeys.HMAC_SECRET.encodeToByteArray())

    private fun call(
        request: ChatRequest,
        team: TeamId = TestKeys.TEAM_ID,
        deployment: Deployment = DEPLOYMENT,
    ): ChatCall = ChatCall(RequestId(Uuid.random()), team, deployment.copy(model = request.model), request)

    private fun key(request: ChatRequest): String = keys.of(call(request)).digest

    private fun chat(
        content: MessageContent? = MessageContent.Text("Hi"),
        extras: JsonValue.Object = JsonValue.Object.EMPTY,
    ): ChatRequest = ChatRequest(ChatRequests.MODEL, listOf(ChatMessage(Role("user"), content)), extras)

    private fun keyOf(value: JsonValue): String = key(chat(extras = obj("member" to value)))

    private fun array(vararg texts: String): JsonValue = JsonValue.Array(texts.map(JsonValue::Text))

    /** Runs [check] on 10 000 generated requests; a failure names the seed that makes the request again. */
    private fun generated(check: (ChatRequests, ChatRequest) -> Unit) {
        val base = System.nanoTime()
        repeat(CASES) { case ->
            val seed = base + case
            val requests = ChatRequests(Random(seed))
            try {
                check(requests, requests.next())
            } catch (failure: AssertionError) {
                throw AssertionError("seed $seed: ${failure.message}", failure)
            }
        }
    }

    @Test
    fun `any one change gives another key`() =
        generated { requests, request ->
            val change = requests.changed(request)

            assertNotEquals(key(request), key(change.apply())) { change.what }
        }

    @Test
    fun `members in another order at the three sorted levels give the same key`() =
        generated { requests, request -> assertEquals(key(request), key(requests.shuffled(request))) }

    @Test
    fun `an excluded member, added or changed, gives the same key`() =
        generated { requests, request ->
            assertEquals(key(request), key(requests.retagged(request)))
        }

    @ParameterizedTest
    @ValueSource(strings = ["metadata", "user", "safety_identifier", "prompt_cache_key"])
    fun `each excluded member counts one level deeper, and in a message`(name: String) {
        val member = obj(name to JsonValue.Text("x"))

        assertEquals(key(chat()), key(chat(extras = member)))
        assertNotEquals(keyOf(JsonValue.Object.EMPTY), keyOf(member))
        val inMessage = chat().run { copy(messages = messages.map { it.copy(extras = member) }) }
        assertNotEquals(key(chat()), key(inMessage))
    }

    @ParameterizedTest
    @ValueSource(strings = ["prompt_cache_options", "service_tier", "store", "seed", "nobody_has_heard_of_it"])
    fun `any other member counts`(name: String) {
        assertNotEquals(key(chat()), key(chat(extras = obj(name to JsonValue.Null))))
    }

    @Test
    fun `values that look alike when written without type or length have keys of their own`() {
        val values =
            listOf(
                array("ab", "c"),
                array("a", "bc"),
                array("abc"),
                JsonValue.Text("1"),
                JsonValue.Number("1"),
                JsonValue.Number("1.0"),
                JsonValue.Object.EMPTY,
                JsonValue.Array(emptyList()),
                JsonValue.Text(""),
                JsonValue.Null,
                JsonValue.Bool(false),
                JsonValue.Text("false"),
                // UTF-8 writes both as '?'.
                JsonValue.Text("\ud83d"),
                JsonValue.Text("\ud83e"),
                JsonValue.Text("?"),
                obj("a" to JsonValue.Null, "b" to JsonValue.Null),
                obj("b" to JsonValue.Null, "a" to JsonValue.Null),
                obj("a" to obj("b" to JsonValue.Null)),
            )

        assertEquals(values.size + 1, (values.map(::keyOf) + key(chat())).toSet().size)
    }

    @Test
    fun `text moved between two messages gives another key`() {
        fun two(
            first: String,
            second: String,
        ) = ChatRequest(
            ChatRequests.MODEL,
            listOf(first, second).map { ChatMessage(Role("user"), MessageContent.Text(it)) },
        )

        assertNotEquals(key(two("one two", "")), key(two("one ", "two")))
    }

    @Test
    fun `the forms of a content have keys of their own`() {
        val text = ContentPart.Text("Hi")
        val opaque = ContentPart.Opaque(obj("type" to JsonValue.Text("text"), "text" to JsonValue.Text("Hi")))
        val contents =
            listOf(
                null,
                MessageContent.Text(""),
                MessageContent.Text("Hi"),
                MessageContent.Parts(emptyList()),
                MessageContent.Parts(listOf(text)),
                MessageContent.Parts(listOf(opaque)),
            )

        assertEquals(contents.size, contents.map { key(chat(it)) }.toSet().size)
    }

    @Test
    fun `another team, provider or model gives another key, and another deployment of the model does not`() {
        val request = chat()
        val key = keys.of(call(request))
        val otherTeam = TeamId(Uuid.parse("01900000-0000-7000-8000-000000000099"))

        assertEquals(TestKeys.TEAM_ID, key.team)
        assertEquals(key, keys.of(call(request)))
        assertEquals(key, keys.of(call(request, deployment = DEPLOYMENT.copy(id = DeploymentId("other")))))
        assertNotEquals(key.digest, keys.of(call(request, team = otherTeam)).digest)
        assertNotEquals(
            key.digest,
            keys.of(call(request, deployment = DEPLOYMENT.copy(provider = ProviderId("other")))).digest,
        )
    }

    @Test
    fun `the resolved model counts, not the client's name for it`() {
        val plain = call(chat())
        val resolved = plain.copy(deployment = DEPLOYMENT.copy(model = ModelName("provider-model")))
        val alias = resolved.copy(request = plain.request.copy(model = ModelName("alias")))

        assertNotEquals(keys.of(plain), keys.of(resolved))
        assertEquals(keys.of(resolved), keys.of(alias))
    }

    @Test
    fun `how a reply is streamed does not count`() {
        assertEquals(key(chat()), key(chat().copy(streamOptions = StreamOptions(includeUsage = true))))
    }

    @Test
    fun `another secret gives another key, and a digest is 64 hex digits`() {
        val key = keys.of(call(chat()))

        assertTrue(Regex("[0-9a-f]{64}").matches(key.digest))
        assertNotEquals(key, CacheKeys("another-secret".encodeToByteArray()).of(call(chat())))
    }

    @Test
    fun `text longer than the encoder's buffer counts to its last character`() {
        val long = "x".repeat(100_000)

        assertNotEquals(key(chat(MessageContent.Text(long + "a"))), key(chat(MessageContent.Text(long + "b"))))
        assertNotEquals(key(chat(MessageContent.Text("a$long"))), key(chat(MessageContent.Text("b$long"))))
    }

    @Test
    fun `a request that searches the web is not cacheable`() {
        assertTrue(chat().isCacheable())
        assertFalse(chat(extras = obj("web_search_options" to JsonValue.Object.EMPTY)).isCacheable())
        assertFalse(chat(extras = obj("web_search_options" to JsonValue.Null)).isCacheable())
        assertTrue(chat(extras = obj("tools" to obj("web_search_options" to JsonValue.Null))).isCacheable())
    }

    private companion object {
        const val CASES = 10_000
        val DEPLOYMENT = Deployment(DeploymentId("openai"), ProviderId("openai"), ChatRequests.MODEL)
    }
}
