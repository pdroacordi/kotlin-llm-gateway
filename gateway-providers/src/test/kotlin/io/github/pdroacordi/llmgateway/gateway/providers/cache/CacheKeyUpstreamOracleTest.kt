package io.github.pdroacordi.llmgateway.gateway.providers.cache

import io.github.pdroacordi.llmgateway.gateway.core.cache.CacheKeys
import io.github.pdroacordi.llmgateway.gateway.core.cache.ChatRequests
import io.github.pdroacordi.llmgateway.gateway.core.chat.ChatCall
import io.github.pdroacordi.llmgateway.gateway.core.chat.ChatRequest
import io.github.pdroacordi.llmgateway.gateway.core.chat.Deployment
import io.github.pdroacordi.llmgateway.gateway.core.chat.DeploymentId
import io.github.pdroacordi.llmgateway.gateway.core.chat.ModelName
import io.github.pdroacordi.llmgateway.gateway.core.chat.ProviderId
import io.github.pdroacordi.llmgateway.gateway.core.request.RequestId
import io.github.pdroacordi.llmgateway.gateway.core.team.TestKeys
import io.github.pdroacordi.llmgateway.gateway.providers.anthropic.AnthropicRequestWriter
import io.github.pdroacordi.llmgateway.gateway.providers.anthropic.WrittenRequest
import io.github.pdroacordi.llmgateway.gateway.providers.json.exactTreeReader
import io.github.pdroacordi.llmgateway.gateway.providers.openai.OpenAiRequestWriter
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode
import kotlin.random.Random
import kotlin.uuid.Uuid

/**
 * The rule of ADR-027 against what the adapters really send: two requests with one key give one body, once the members
 * left out on purpose, and the member order at the three sorted levels, are taken away.
 */
class CacheKeyUpstreamOracleTest {
    private val mapper = JsonMapper.builder().build()
    private val anthropic = AnthropicRequestWriter(mapper.nodeFactory, mapper.exactTreeReader(), 4096)
    private val keys = CacheKeys(TestKeys.HMAC_SECRET.encodeToByteArray())

    private fun call(
        request: ChatRequest,
        provider: String,
    ): ChatCall {
        val deployment =
            Deployment(DeploymentId(provider), ProviderId(provider), ModelName("up-${request.model.value}"))
        return ChatCall(RequestId(Uuid.random()), TestKeys.TEAM_ID, deployment, request)
    }

    private fun openAiBody(call: ChatCall): String {
        val body = OpenAiRequestWriter.write(call, mapper.nodeFactory)
        body.remove(ChatRequests.EXCLUDED)
        return comparable(body)
    }

    /** Which member a refusal names depends on their order, so every refusal is the same: nothing is sent. */
    private fun anthropicBody(call: ChatCall): String =
        when (val written = anthropic.write(call)) {
            is WrittenRequest.Refused -> {
                REFUSED
            }

            is WrittenRequest.Body -> {
                // Its only member is made from `safety_identifier` or `user`.
                written.tree.remove("metadata")
                comparable(written.tree)
            }
        }

    private fun comparable(body: ObjectNode): String {
        body.path("messages").forEach { message ->
            message
                .path("content")
                .filterIsInstance<ObjectNode>()
                .filter { it.path("type").asString("") == "text" }
                .forEach(::sort)
            sort(message as ObjectNode)
        }
        sort(body)
        return mapper.writeValueAsString(body)
    }

    private fun sort(node: ObjectNode) {
        val members = node.properties().map { it.key to it.value }.sortedBy { it.first }
        node.removeAll()
        members.forEach { (name, value) -> node.set(name, value) }
    }

    private class Tally {
        var equalKeys = 0
        var otherBodies = 0
        var refusals = 0
    }

    private fun pairs(
        provider: String,
        translatable: Boolean,
        body: (ChatCall) -> String,
    ): Tally {
        val tally = Tally()
        val base = System.nanoTime()
        repeat(PAIRS) { case ->
            val requests = ChatRequests(Random(base + case), translatable)
            val request = requests.next()
            val other = if (case % 2 == 0) requests.retagged(request) else requests.changed(request).apply()
            val (one, two) = call(request, provider) to call(other, provider)
            val (first, second) = body(one) to body(two)
            if (keys.of(one) == keys.of(two)) {
                assertEquals(first, second) { "seed ${base + case}" }
                tally.equalKeys += 1
            } else if (first != second) {
                tally.otherBodies += 1
            }
            if (first == REFUSED) tally.refusals += 1
        }
        return tally
    }

    @Test
    fun `one key is one OpenAI body`() {
        val tally = pairs("openai", translatable = false, ::openAiBody)

        // Without both kinds of pair the comparison would prove nothing.
        assertEquals(PAIRS / 2, tally.equalKeys)
        assertTrue(tally.otherBodies > PAIRS / 4) { "${tally.otherBodies} pairs with other bodies" }
    }

    @Test
    fun `one key is one Anthropic body`() {
        val tally = pairs("anthropic", translatable = true, ::anthropicBody)

        assertEquals(PAIRS / 2, tally.equalKeys)
        assertEquals(0, tally.refusals)
        assertTrue(tally.otherBodies > PAIRS / 4) { "${tally.otherBodies} pairs with other bodies" }
    }

    @Test
    fun `one key is one Anthropic body, or one refusal, for members it does not know too`() {
        val tally = pairs("anthropic", translatable = false, ::anthropicBody)

        assertEquals(PAIRS / 2, tally.equalKeys)
    }

    private companion object {
        const val PAIRS = 10_000
        const val REFUSED = "refused"
    }
}
