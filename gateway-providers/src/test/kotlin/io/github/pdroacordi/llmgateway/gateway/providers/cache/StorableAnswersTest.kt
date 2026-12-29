package io.github.pdroacordi.llmgateway.gateway.providers.cache

import io.github.pdroacordi.llmgateway.gateway.core.cache.CacheDirectives
import io.github.pdroacordi.llmgateway.gateway.core.cache.CacheTtl
import io.github.pdroacordi.llmgateway.gateway.core.cache.ChatRequests
import io.github.pdroacordi.llmgateway.gateway.core.cache.NotStored
import io.github.pdroacordi.llmgateway.gateway.core.cache.TestResponseCache
import io.github.pdroacordi.llmgateway.gateway.core.chat.ChatCall
import io.github.pdroacordi.llmgateway.gateway.core.chat.ChatMessage
import io.github.pdroacordi.llmgateway.gateway.core.chat.ChatRequest
import io.github.pdroacordi.llmgateway.gateway.core.chat.Deployment
import io.github.pdroacordi.llmgateway.gateway.core.chat.DeploymentId
import io.github.pdroacordi.llmgateway.gateway.core.chat.FinishReason
import io.github.pdroacordi.llmgateway.gateway.core.chat.MessageContent
import io.github.pdroacordi.llmgateway.gateway.core.chat.ProviderId
import io.github.pdroacordi.llmgateway.gateway.core.chat.ProviderResult
import io.github.pdroacordi.llmgateway.gateway.core.chat.Role
import io.github.pdroacordi.llmgateway.gateway.core.request.RequestId
import io.github.pdroacordi.llmgateway.gateway.core.team.TestKeys
import io.github.pdroacordi.llmgateway.gateway.core.trace.RecordingTrace
import io.github.pdroacordi.llmgateway.gateway.providers.anthropic.AnthropicResponseReader
import io.github.pdroacordi.llmgateway.gateway.providers.json.exactTreeReader
import io.github.pdroacordi.llmgateway.gateway.providers.openai.OpenAiResponseReader
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import tools.jackson.databind.json.JsonMapper
import java.time.Clock
import kotlin.uuid.Uuid

/** What a provider says about the end of an answer, through the real readers to the offer to the cache. */
class StorableAnswersTest {
    private val mapper = JsonMapper.builder().build()
    private val anthropic = AnthropicResponseReader(mapper.exactTreeReader(), mapper, Clock.systemUTC())
    private val openAi = OpenAiResponseReader(mapper.exactTreeReader())
    private val fixture = TestResponseCache()

    private fun anthropic(
        end: String,
        content: String = TEXT,
    ): ProviderResult.Completed =
        read(
            anthropic::read,
            """{"id":"msg_1","model":"m","content":[$content]$end,"usage":{"input_tokens":1,"output_tokens":2}}""",
        )

    private fun openAi(end: String): ProviderResult.Completed =
        read(
            openAi::read,
            """{"id":"c","object":"chat.completion","created":1,"model":"m","choices":[{"index":0,
            "message":{"role":"assistant","content":"The answer is"}$end}],
            "usage":{"prompt_tokens":1,"completion_tokens":2,"total_tokens":3}}""",
        )

    private fun read(
        reader: (ByteArray) -> ProviderResult.Completed?,
        body: String,
    ): ProviderResult.Completed = checkNotNull(reader(body.encodeToByteArray()))

    /** The number offered to the store, and the number kept out as incomplete. */
    private suspend fun offered(result: ProviderResult.Completed): Pair<Int, Long> {
        fixture.lifetime(CacheTtl(60))
        val deployment = Deployment(DeploymentId("d"), ProviderId("p"), ChatRequests.MODEL)
        val call = ChatCall(RequestId(Uuid.random()), TestKeys.TEAM_ID, deployment, REQUEST)
        val miss = fixture.cache.lookup(call, CacheDirectives(), RecordingTrace())
        fixture.cache.offer(call, miss, result)
        return fixture.writes.offered.size to
            fixture.cache
                .stats()
                .notStored
                .getValue(NotStored.INCOMPLETE)
    }

    @ParameterizedTest
    @ValueSource(strings = ["end_turn", "stop_sequence"])
    fun `an Anthropic answer with a known end is stored`(reason: String) =
        runTest {
            assertEquals(1 to 0L, offered(anthropic(""","stop_reason":"$reason"""")))
        }

    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = [
            ""","stop_reason":"output_budget_exhausted"""",
            ""","stop_reason":null""",
            ""","stop_reason":7""",
            "''",
        ],
    )
    fun `one with an end nobody knows is stop to the client, and is not stored`(end: String) =
        runTest {
            listOf(TEXT, "$TEXT,$TOOL_USE").forEach { content ->
                val result = anthropic(end, content)

                assertEquals(
                    FinishReason("stop"),
                    result.completion.choices
                        .single()
                        .finishReason,
                )
                assertEquals(0, offered(result).first)
            }
            assertEquals(2L, fixture.cache.stats().notStored[NotStored.INCOMPLETE])
        }

    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = [
            ""","finish_reason":"stop"|1""",
            ""","finish_reason":"output_budget_exhausted"|0""",
            ""","finish_reason":null|0""",
            "''|0",
        ],
    )
    fun `an OpenAI answer is stored only with a known end`(
        end: String,
        stored: Int,
    ) = runTest {
        assertEquals(stored to 1L - stored, offered(openAi(end)))
    }

    private companion object {
        val REQUEST = ChatRequest(ChatRequests.MODEL, listOf(ChatMessage(Role("user"), MessageContent.Text("Hi"))))
        const val TEXT = """{"type":"text","text":"The answer is"}"""
        const val TOOL_USE = """{"type":"tool_use","id":"t","name":"g","input":{}}"""
    }
}
