package io.github.pdroacordi.llmgateway.gateway.core.chat

import io.github.pdroacordi.llmgateway.gateway.core.error.ProviderFailure
import io.github.pdroacordi.llmgateway.gateway.core.json.JsonValue
import io.github.pdroacordi.llmgateway.gateway.core.request.RequestId
import io.github.pdroacordi.llmgateway.gateway.core.team.TestKeys
import io.github.pdroacordi.llmgateway.gateway.core.trace.Ending
import io.github.pdroacordi.llmgateway.gateway.core.trace.Generation
import io.github.pdroacordi.llmgateway.gateway.core.trace.RecordingTrace
import io.github.pdroacordi.llmgateway.gateway.core.trace.Stage
import io.github.pdroacordi.llmgateway.gateway.core.trace.StageResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.time.TestTimeSource
import kotlin.uuid.Uuid

class ChatCompletionServiceTest {
    private class RecordingPort(
        private val answer: suspend (ChatCall) -> ProviderResult,
    ) : ChatModelPort {
        val calls = mutableListOf<ChatCall>()

        override suspend fun complete(call: ChatCall): ProviderResult {
            calls += call
            return answer(call)
        }

        override fun stream(call: ChatCall): Flow<ProviderStreamEvent> = error("not used by a completion")
    }

    private val trace = RecordingTrace()

    private fun service(port: ChatModelPort): ChatCompletionService =
        ChatCompletionService({ DEPLOYMENT.copy(model = it) }, port, UsageEstimator(), TestTimeSource())

    @Test
    fun `the resolved deployment, the request and its ID reach the port`() =
        runTest {
            val port = RecordingPort { ProviderResult.Completed(COMPLETION, PROVIDER_USAGE) }

            service(port).complete(REQUEST_ID, TestKeys.TEAM_ID, REQUEST, trace)

            assertEquals(listOf(ChatCall(REQUEST_ID, TestKeys.TEAM_ID, DEPLOYMENT, REQUEST)), port.calls)
        }

    @Test
    fun `the provider's usage is kept and not flagged`() =
        runTest {
            val port = RecordingPort { ProviderResult.Completed(COMPLETION, PROVIDER_USAGE) }

            val outcome = service(port).complete(REQUEST_ID, TestKeys.TEAM_ID, REQUEST, trace)

            assertEquals(ChatOutcome.Answered(DEPLOYMENT, COMPLETION, PROVIDER_USAGE), outcome)
            assertFalse((outcome as ChatOutcome.Answered).usage.estimated)
        }

    @Test
    fun `omitted usage is estimated and flagged`() =
        runTest {
            val port = RecordingPort { ProviderResult.Completed(COMPLETION, null) }

            val outcome = service(port).complete(REQUEST_ID, TestKeys.TEAM_ID, REQUEST, trace) as ChatOutcome.Answered

            assertTrue(outcome.usage.estimated)
            assertEquals(UsageEstimator().estimate(REQUEST, COMPLETION), outcome.usage)
            assertNull(outcome.usage.cachedInputTokens)
        }

    @Test
    fun `a tool-only reply with omitted usage is estimated above 0 and flagged`() =
        runTest {
            val port = RecordingPort { ProviderResult.Completed(TOOL_COMPLETION, null) }

            val outcome = service(port).complete(REQUEST_ID, TestKeys.TEAM_ID, REQUEST, trace) as ChatOutcome.Answered

            assertTrue(outcome.usage.estimated)
            assertEquals(TokenCount(7), outcome.usage.outputTokens)
        }

    @Test
    fun `a failure comes back as Rejected with the same value`() =
        runTest {
            val failure = ProviderFailure.RejectedByProvider(400, "bad_thing", "seed")
            val port = RecordingPort { ProviderResult.Failed(failure) }

            assertEquals(
                ChatOutcome.Rejected(failure),
                service(port).complete(REQUEST_ID, TestKeys.TEAM_ID, REQUEST, trace),
            )
        }

    @Test
    fun `cancelling the caller cancels the port call`() =
        runTest {
            val entered = CompletableDeferred<Unit>()
            val port =
                RecordingPort {
                    entered.complete(Unit)
                    awaitCancellation()
                }

            val call =
                async(
                    start = CoroutineStart.UNDISPATCHED,
                ) { service(port).complete(REQUEST_ID, TestKeys.TEAM_ID, REQUEST, trace) }
            entered.await()
            call.cancel()

            assertThrows<CancellationException> { call.await() }
            assertEquals(StageResult(Ending.Cancelled), trace.onlyResult())
        }

    @Test
    fun `an answer gives one span with the deployment and what the reply says`() =
        runTest {
            val choices =
                listOf(
                    ChatChoice(1, AssistantMessage("b"), null),
                    ChatChoice(0, AssistantMessage("a"), FinishReason("stop")),
                )
            val port = RecordingPort { ProviderResult.Completed(COMPLETION.copy(choices = choices), PROVIDER_USAGE) }

            service(port).complete(REQUEST_ID, TestKeys.TEAM_ID, REQUEST, trace)

            assertEquals(Stage.Chat(DEPLOYMENT, stream = false), trace.spans.single().stage)
            assertEquals(
                StageResult(
                    Ending.Passed,
                    Generation(
                        "chatcmpl-1",
                        ModelName("mock-chat"),
                        listOf(FinishReason("stop"), null),
                        PROVIDER_USAGE,
                    ),
                ),
                trace.onlyResult(),
            )
        }

    @Test
    fun `a failure gives one span with its status and code and no generation`() =
        runTest {
            val port = RecordingPort { ProviderResult.Failed(ProviderFailure.UpstreamTimeout) }

            service(port).complete(REQUEST_ID, TestKeys.TEAM_ID, REQUEST, trace)

            assertEquals(StageResult(Ending.Failed(504, "upstream_timeout")), trace.onlyResult())
        }

    @Test
    fun `a bug in the port gives one crashed span and propagates`() =
        runTest {
            val port = RecordingPort { error("a bug in the port") }

            assertThrows<IllegalStateException> {
                service(port).complete(REQUEST_ID, TestKeys.TEAM_ID, REQUEST, trace)
            }
            assertEquals(StageResult(Ending.Crashed), trace.onlyResult())
        }

    private companion object {
        val REQUEST_ID = RequestId(Uuid.parse("01890a5d-ac96-774b-bcce-b302099a8057"))
        val DEPLOYMENT = Deployment(DeploymentId("openai"), ProviderId("openai"), ModelName("mock-chat"))
        val REQUEST =
            ChatRequest(ModelName("mock-chat"), listOf(ChatMessage(Role("user"), MessageContent.Text("Hi"))))
        val COMPLETION =
            ChatCompletion(
                "chatcmpl-1",
                1793750400,
                ModelName("mock-chat"),
                listOf(ChatChoice(0, AssistantMessage("Hi there"), FinishReason("stop"))),
            )
        val FUNCTION =
            JsonValue.Object(
                mapOf(
                    "name" to JsonValue.Text("get_weather"),
                    "arguments" to JsonValue.Text("""{"city":"Paris"}"""),
                ),
            )
        val TOOL_CALLS = JsonValue.Array(listOf(JsonValue.Object(mapOf("function" to FUNCTION))))
        val TOOL_MESSAGE = AssistantMessage(null, JsonValue.Object(mapOf("tool_calls" to TOOL_CALLS)))
        val TOOL_COMPLETION = COMPLETION.copy(choices = listOf(ChatChoice(0, TOOL_MESSAGE, FinishReason("tool_calls"))))
        val PROVIDER_USAGE = Usage(TokenCount(14), TokenCount(2), TokenCount(0))
    }
}
