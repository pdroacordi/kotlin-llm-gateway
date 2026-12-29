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
import io.github.pdroacordi.llmgateway.gateway.core.json.JsonValue
import io.github.pdroacordi.llmgateway.gateway.core.request.RequestId
import io.github.pdroacordi.llmgateway.gateway.core.team.TestKeys
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import kotlin.uuid.Uuid

/**
 * One key, computed outside the gateway from the encoding's description. When this fails, replicas of the two versions
 * would read each other's entries: raise the version in `RedisResponseCache`'s key names, then change the digest.
 */
class CacheKeyGoldenTest {
    @Test
    fun `the key of one request does not change without a new version`() {
        val request =
            ChatRequest(
                ModelName("gpt-x"),
                listOf(
                    ChatMessage(Role("system"), MessageContent.Text("Be brief.")),
                    ChatMessage(
                        Role("user"),
                        MessageContent.Parts(
                            listOf(
                                ContentPart.Text("Ol\u00e1 \ud83d\ude00", obj("cache_control" to JsonValue.Null)),
                                ContentPart.Opaque(obj("type" to JsonValue.Text("image_url"))),
                            ),
                        ),
                        obj("name" to JsonValue.Text("ana")),
                    ),
                    ChatMessage(Role("assistant"), null, obj("tool_calls" to JsonValue.Array(emptyList()))),
                ),
                obj(
                    "user" to JsonValue.Text("left out"),
                    "temperature" to JsonValue.Number("0.70"),
                    "response_format" to obj("z" to JsonValue.Bool(true), "a" to JsonValue.Bool(false)),
                ),
            )
        val deployment = Deployment(DeploymentId("openai"), ProviderId("openai"), ModelName("gpt-x"))
        val call = ChatCall(RequestId(Uuid.random()), TestKeys.TEAM_ID, deployment, request)

        assertEquals(
            "916be0f4a39cf0ec456d31de18f9aa44479ea9629eca784814d0e7070c738857",
            CacheKeys(TestKeys.HMAC_SECRET.encodeToByteArray()).of(call).digest,
        )
    }
}
