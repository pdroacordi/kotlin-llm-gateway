package io.github.pdroacordi.llmgateway.gateway.core.embedding

import io.github.pdroacordi.llmgateway.gateway.core.chat.Deployment
import io.github.pdroacordi.llmgateway.gateway.core.chat.DeploymentId
import io.github.pdroacordi.llmgateway.gateway.core.chat.ModelName
import io.github.pdroacordi.llmgateway.gateway.core.chat.ProviderId
import io.github.pdroacordi.llmgateway.gateway.core.chat.TokenCount
import io.github.pdroacordi.llmgateway.gateway.core.chat.Usage
import io.github.pdroacordi.llmgateway.gateway.core.chat.UsageEstimator
import io.github.pdroacordi.llmgateway.gateway.core.cost.CallCost
import io.github.pdroacordi.llmgateway.gateway.core.cost.CallIndex
import io.github.pdroacordi.llmgateway.gateway.core.cost.CallOperation
import io.github.pdroacordi.llmgateway.gateway.core.cost.CallOutcome
import io.github.pdroacordi.llmgateway.gateway.core.cost.MeteredCall
import io.github.pdroacordi.llmgateway.gateway.core.cost.TestMeter
import io.github.pdroacordi.llmgateway.gateway.core.cost.UnpricedReason
import io.github.pdroacordi.llmgateway.gateway.core.cost.UsageEvent
import io.github.pdroacordi.llmgateway.gateway.core.cost.UsageEventId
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
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.uuid.Uuid

class EmbeddingServiceTest {
    private class RecordingPort(
        private val answer: suspend (EmbeddingCall) -> EmbeddingResult,
    ) : EmbeddingModelPort {
        val calls = mutableListOf<EmbeddingCall>()

        override suspend fun embed(call: EmbeddingCall): EmbeddingResult {
            calls += call
            return answer(call)
        }
    }

    private val trace = RecordingTrace()
    private val metered = TestMeter(DEPLOYMENT)

    private fun event(
        outcome: CallOutcome,
        usage: Usage? = null,
        responseModel: ModelName? = null,
    ): UsageEvent =
        UsageEvent(
            MeteredCall(
                UsageEventId(REQUEST_ID, CallIndex.FIRST),
                TestKeys.TEAM_ID,
                CallOperation.EMBEDDINGS,
                DEPLOYMENT,
            ),
            outcome,
            responseModel,
            usage,
            usage?.let(metered::costOf) ?: CallCost.Unpriced(UnpricedReason.USAGE_UNKNOWN),
            TestMeter.ENDED_AT,
        )

    private fun service(port: EmbeddingModelPort): EmbeddingService =
        EmbeddingService({ DEPLOYMENT.copy(model = it) }, port, UsageEstimator(), metered.meter)

    @Test
    fun `the resolved deployment, the input, the extras and the IDs reach the port`() =
        runTest {
            val port = RecordingPort { EmbeddingResult.Embedded(LIST, PROVIDER_USAGE) }

            service(port).embed(REQUEST_ID, TestKeys.TEAM_ID, REQUEST, trace)

            assertEquals(listOf(EmbeddingCall(REQUEST_ID, TestKeys.TEAM_ID, DEPLOYMENT, INPUT, EXTRAS)), port.calls)
        }

    @Test
    fun `a port too busy to answer is the outcome Busy`() =
        runTest {
            val port = RecordingPort { EmbeddingResult.Busy }

            assertEquals(EmbeddingOutcome.Busy, service(port).embed(REQUEST_ID, TestKeys.TEAM_ID, REQUEST, trace))
            assertEquals(StageResult(Ending.Failed(503, "gateway_overloaded")), trace.onlyResult())
        }

    @Test
    fun `the provider's usage is kept and not flagged`() =
        runTest {
            val port = RecordingPort { EmbeddingResult.Embedded(LIST, PROVIDER_USAGE) }

            val outcome = service(port).embed(REQUEST_ID, TestKeys.TEAM_ID, REQUEST, trace)

            assertEquals(
                EmbeddingOutcome.Answered(DEPLOYMENT, LIST, PROVIDER_USAGE, metered.costOf(PROVIDER_USAGE)),
                outcome,
            )
            assertEquals(Stage.Embeddings(DEPLOYMENT), trace.spans.single().stage)
            assertEquals(
                StageResult(Ending.Passed, Generation(null, MODEL, emptyList(), PROVIDER_USAGE)),
                trace.onlyResult(),
            )
            assertFalse((outcome as EmbeddingOutcome.Answered).usage.estimated)
        }

    @Test
    fun `omitted usage is estimated from the input and flagged`() =
        runTest {
            val port = RecordingPort { EmbeddingResult.Embedded(LIST, null) }

            val outcome = service(port).embed(REQUEST_ID, TestKeys.TEAM_ID, REQUEST, trace) as EmbeddingOutcome.Answered

            assertTrue(outcome.usage.estimated)
            assertEquals(TokenCount(2), outcome.usage.inputTokens)
        }

    @Test
    fun `a failure comes back as Rejected with the same value`() =
        runTest {
            val failure = ProviderFailure.RejectedByProvider(400, "bad_thing", "input")
            val port = RecordingPort { EmbeddingResult.Failed(failure) }

            assertEquals(
                EmbeddingOutcome.Rejected(failure),
                service(port).embed(REQUEST_ID, TestKeys.TEAM_ID, REQUEST, trace),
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
                async(start = CoroutineStart.UNDISPATCHED) {
                    service(port).embed(REQUEST_ID, TestKeys.TEAM_ID, REQUEST, trace)
                }
            entered.await()
            call.cancel()

            assertThrows<CancellationException> { call.await() }
            assertEquals(StageResult(Ending.Cancelled), trace.onlyResult())
        }

    @Test
    fun `an answer is one event, with the cost the caller gets`() =
        runTest {
            val outcome =
                service(RecordingPort { EmbeddingResult.Embedded(LIST, PROVIDER_USAGE) })
                    .embed(REQUEST_ID, TestKeys.TEAM_ID, REQUEST, trace) as EmbeddingOutcome.Answered

            assertEquals(event(CallOutcome.ANSWERED, PROVIDER_USAGE, MODEL), metered.sink.only())
            assertEquals(metered.sink.only().cost, outcome.cost)
        }

    @Test
    fun `a call with an unknown end is one event with no tokens`() =
        runTest {
            service(RecordingPort { EmbeddingResult.Failed(ProviderFailure.UpstreamError) })
                .embed(REQUEST_ID, TestKeys.TEAM_ID, REQUEST, trace)

            assertEquals(event(CallOutcome.FAILED), metered.sink.only())
        }

    @Test
    fun `a refused call and a busy gateway are no event`() =
        runTest {
            service(RecordingPort { EmbeddingResult.Failed(ProviderFailure.UpstreamAuthFailed) })
                .embed(REQUEST_ID, TestKeys.TEAM_ID, REQUEST, trace)
            service(RecordingPort { EmbeddingResult.Busy }).embed(REQUEST_ID, TestKeys.TEAM_ID, REQUEST, trace)

            assertTrue(metered.sink.events.isEmpty()) { metered.sink.events.toString() }
        }

    @Test
    fun `a reply lost to a shutdown is one event with no tokens, and the caller sees Busy`() =
        runTest {
            val port = RecordingPort { EmbeddingResult.Abandoned }

            assertEquals(EmbeddingOutcome.Busy, service(port).embed(REQUEST_ID, TestKeys.TEAM_ID, REQUEST, trace))

            assertEquals(event(CallOutcome.FAILED), metered.sink.only())
            assertEquals(StageResult(Ending.Failed(503, "gateway_overloaded")), trace.onlyResult())
        }

    @Test
    fun `a cancelled call and a bug in the port are one event each`() =
        runTest {
            val call =
                async(start = CoroutineStart.UNDISPATCHED) {
                    service(RecordingPort { awaitCancellation() }).embed(REQUEST_ID, TestKeys.TEAM_ID, REQUEST, trace)
                }
            call.cancel()
            assertThrows<CancellationException> { call.await() }
            assertThrows<IllegalStateException> {
                service(RecordingPort { error("a bug") }).embed(REQUEST_ID, TestKeys.TEAM_ID, REQUEST, trace)
            }

            assertEquals(listOf(event(CallOutcome.CANCELLED), event(CallOutcome.CRASHED)), metered.sink.events)
        }

    private companion object {
        val REQUEST_ID = RequestId(Uuid.parse("01890a5d-ac96-774b-bcce-b302099a8057"))
        val MODEL = ModelName("mock-embedding")
        val DEPLOYMENT = Deployment(DeploymentId("openai"), ProviderId("openai"), MODEL)
        val INPUT = EmbeddingInput.Text("12345")
        val EXTRAS = JsonValue.Object(mapOf("dimensions" to JsonValue.Number("3")))
        val REQUEST = EmbeddingRequest(MODEL, INPUT, EXTRAS)
        val LIST = EmbeddingList(MODEL, listOf(Embedding(0, RawJson("[0.5]".encodeToByteArray()))))
        val PROVIDER_USAGE = Usage(TokenCount(14), TokenCount(0))
    }
}
