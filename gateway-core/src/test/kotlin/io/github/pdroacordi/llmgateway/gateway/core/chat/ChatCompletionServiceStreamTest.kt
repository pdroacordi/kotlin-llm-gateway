package io.github.pdroacordi.llmgateway.gateway.core.chat

import io.github.pdroacordi.llmgateway.gateway.core.error.ProviderFailure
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
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TestTimeSource
import kotlin.uuid.Uuid

class ChatCompletionServiceStreamTest {
    private class RecordingPort(
        private val answer: (ChatCall) -> Flow<ProviderStreamEvent>,
    ) : ChatModelPort {
        val calls = mutableListOf<ChatCall>()

        override suspend fun complete(call: ChatCall): ProviderResult = error("not used by a stream")

        override fun stream(call: ChatCall): Flow<ProviderStreamEvent> {
            calls += call
            return answer(call)
        }
    }

    private val summaries = mutableListOf<StreamSummary>()

    private val trace = RecordingTrace()
    private val time = TestTimeSource()

    private fun service(port: ChatModelPort): ChatCompletionService =
        ChatCompletionService({ DEPLOYMENT.copy(model = it) }, port, UsageEstimator(), time)

    private fun stream(port: ChatModelPort): Flow<ChatStreamEvent> =
        service(port).stream(REQUEST_ID, TestKeys.TEAM_ID, REQUEST, trace) { summaries += it }

    @Test
    fun `the flow is cold, no port call before collection`() =
        runTest {
            val port = RecordingPort { flowOf(CHUNK, ProviderStreamEvent.Completed) }

            val events = stream(port)

            assertTrue(port.calls.isEmpty())
            events.collect()
            assertEquals(1, port.calls.size)
        }

    @Test
    fun `the resolved deployment, the request and its ID reach the port`() =
        runTest {
            val port = RecordingPort { flowOf(CHUNK, ProviderStreamEvent.Completed) }

            stream(port).collect()

            assertEquals(listOf(ChatCall(REQUEST_ID, TestKeys.TEAM_ID, DEPLOYMENT, REQUEST)), port.calls)
        }

    @Test
    fun `a completed stream gives its events and onEnd once`() =
        runTest {
            val port = RecordingPort { flowOf(CHUNK, ProviderStreamEvent.Completed) }

            val events = stream(port).toList()

            assertEquals(ChatStreamEvent.Started(DEPLOYMENT), events.first())
            assertTrue(events.last() is ChatStreamEvent.Completed)
            assertEquals(StreamOutcome.Completed, summaries.single().outcome)
        }

    @Test
    fun `a failed stream gives Failed and onEnd once`() =
        runTest {
            val port = RecordingPort { flowOf(ProviderStreamEvent.Failed(ProviderFailure.UpstreamTimeout)) }

            val events = stream(port).toList()

            assertEquals(listOf(ChatStreamEvent.Failed(ProviderFailure.UpstreamTimeout)), events)
            assertEquals(StreamOutcome.Failed(ProviderFailure.UpstreamTimeout), summaries.single().outcome)
        }

    @Test
    fun `a cancelled collector gives Cancelled, onEnd once, and the CancellationException propagates`() =
        runTest {
            val first = CompletableDeferred<Unit>()
            val port =
                RecordingPort {
                    flow {
                        emit(CHUNK)
                        awaitCancellation()
                    }
                }

            val collecting =
                async(start = CoroutineStart.UNDISPATCHED) {
                    stream(port).collect { if (it is ChatStreamEvent.Chunk) first.complete(Unit) }
                }
            first.await()
            collecting.cancel()

            assertThrows<CancellationException> { collecting.await() }
            assertEquals(StreamOutcome.Cancelled, summaries.single().outcome)
            assertTrue(summaries.single().started)
        }

    @Test
    fun `a collector that stops early gives one onEnd`() =
        runTest {
            val port = RecordingPort { flowOf(CHUNK, CHUNK, ProviderStreamEvent.Completed) }

            stream(port).first()

            assertEquals(1, summaries.size)
        }

    @Test
    fun `a thrown bug propagates with one onEnd and outcome Crashed`() =
        runTest {
            val port =
                RecordingPort {
                    flow {
                        emit(CHUNK)
                        error("a bug in the port")
                    }
                }

            val failure = assertThrows<IllegalStateException> { stream(port).collect() }

            assertEquals("a bug in the port", failure.message)
            assertEquals(StreamOutcome.Crashed, summaries.single().outcome)
        }

    @Test
    fun `a port that ends with no terminal event is a bug, not an empty success`() =
        runTest {
            val port = RecordingPort { flowOf(CHUNK) }

            assertThrows<IllegalStateException> { stream(port).collect() }
            assertEquals(StreamOutcome.Crashed, summaries.single().outcome)
        }

    @Test
    fun `a flow never collected begins no span`() =
        runTest {
            val uncollected = stream(RecordingPort { flowOf(CHUNK, ProviderStreamEvent.Completed) })

            assertNotNull(uncollected)
            assertTrue(trace.spans.isEmpty())
        }

    @Test
    fun `a flow cancelled before it is collected begins no span`() =
        runTest {
            val events = stream(RecordingPort { flowOf(CHUNK, ProviderStreamEvent.Completed) })
            val collecting = launch { events.collect() }
            collecting.cancel()
            collecting.join()

            assertTrue(trace.spans.isEmpty())
            assertTrue(summaries.isEmpty())
        }

    @Test
    fun `a completed stream ends its span once with what the summary says`() =
        runTest {
            val finish = ChunkChoice(0, ChunkDelta(), FinishReason("stop"))
            val port =
                RecordingPort {
                    flow {
                        time += 40.milliseconds
                        emit(CHUNK)
                        emit(ProviderStreamEvent.Chunk(CHUNK.chunk.copy(choices = listOf(finish), usage = USAGE)))
                        emit(ProviderStreamEvent.Completed)
                    }
                }

            stream(port).collect()

            assertEquals(Stage.Chat(DEPLOYMENT, stream = true), trace.spans.single().stage)
            assertEquals(
                StageResult(
                    Ending.Passed,
                    Generation("chatcmpl-1", MODEL, listOf(FinishReason("stop")), USAGE, 40.milliseconds),
                ),
                trace.onlyResult(),
            )
        }

    @Test
    fun `a failure before Started ends the span with its code and no invented tokens`() =
        runTest {
            stream(RecordingPort { flowOf(ProviderStreamEvent.Failed(ProviderFailure.UpstreamTimeout)) }).collect()

            assertEquals(Ending.Failed(504, "upstream_timeout"), trace.onlyResult().ending)
            assertNull(trace.onlyResult().generation?.usage)
        }

    @Test
    fun `a failure after Started ends the span with its code and the flagged estimate`() =
        runTest {
            stream(
                RecordingPort { flowOf(CHUNK, ProviderStreamEvent.Failed(ProviderFailure.UpstreamError)) },
            ).collect()

            assertEquals(Ending.Failed(502, "upstream_error"), trace.onlyResult().ending)
            assertEquals(
                true,
                trace
                    .onlyResult()
                    .generation
                    ?.usage
                    ?.estimated,
            )
        }

    @Test
    fun `a cancelled and a crashed stream each end their span once`() =
        runTest {
            val collecting =
                async(start = CoroutineStart.UNDISPATCHED) {
                    stream(
                        RecordingPort {
                            flow {
                                emit(CHUNK)
                                awaitCancellation()
                            }
                        },
                    ).collect()
                }
            collecting.cancel()
            assertThrows<CancellationException> { collecting.await() }
            assertThrows<IllegalStateException> { stream(RecordingPort { flow { error("a bug") } }).collect() }

            assertEquals(
                listOf(listOf(Ending.Cancelled), listOf(Ending.Crashed)),
                trace.spans.map { span -> span.ends.map { it.ending } },
            )
        }

    @Test
    fun `an onEnd that throws does not lose the span`() =
        runTest {
            val port = RecordingPort { flowOf(CHUNK, ProviderStreamEvent.Completed) }
            val events = service(port).stream(REQUEST_ID, TestKeys.TEAM_ID, REQUEST, trace) { error("a bug in onEnd") }

            assertThrows<IllegalStateException> { events.collect() }

            assertEquals(Ending.Passed, trace.onlyResult().ending)
        }

    private companion object {
        val USAGE = Usage(TokenCount(14), TokenCount(2))
        val REQUEST_ID = RequestId(Uuid.parse("01890a5d-ac96-774b-bcce-b302099a8057"))
        val MODEL = ModelName("mock-chat")
        val DEPLOYMENT = Deployment(DeploymentId("openai"), ProviderId("openai"), MODEL)
        val REQUEST = ChatRequest(MODEL, listOf(ChatMessage(Role("user"), MessageContent.Text("Hi"))))
        val CHUNK =
            ProviderStreamEvent.Chunk(
                ChatChunk("chatcmpl-1", 1793750400, MODEL, listOf(ChunkChoice(0, ChunkDelta("Hi")))),
            )
    }
}
