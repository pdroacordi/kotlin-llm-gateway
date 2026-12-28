package io.github.pdroacordi.llmgateway.gateway.core.trace

import io.github.pdroacordi.llmgateway.gateway.core.error.GatewayError
import io.github.pdroacordi.llmgateway.gateway.core.error.ProviderFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class StageHelperTest {
    private val trace = RecordingTrace()

    @Test
    fun `a result ends the span once with what the mapping gives`() =
        runTest {
            val answer = trace.stage(STAGE, { StageResult(Ending.Failed(it, "code")) }) { 503 }

            assertEquals(503, answer)
            assertEquals(STAGE, trace.spans.single().stage)
            assertEquals(StageResult(Ending.Failed(503, "code")), trace.onlyResult())
        }

    @Test
    fun `a bug ends the span once as crashed and is the exception thrown`() =
        runTest {
            val bug = IllegalStateException("a bug")

            val thrown = assertThrows<IllegalStateException> { trace.stage<Unit>(STAGE, { PASSED }) { throw bug } }

            assertSame(bug, thrown)
            assertEquals(StageResult(Ending.Crashed), trace.onlyResult())
        }

    @Test
    fun `a cancellation ends the span once as cancelled and propagates`() =
        runTest {
            val entered = CompletableDeferred<Unit>()
            val call =
                async(start = CoroutineStart.UNDISPATCHED) {
                    trace.stage<Unit>(STAGE, { PASSED }) {
                        entered.complete(Unit)
                        awaitCancellation()
                    }
                }
            entered.await()
            call.cancel()

            assertThrows<CancellationException> { call.await() }
            assertEquals(StageResult(Ending.Cancelled), trace.onlyResult())
        }

    @Test
    fun `Untraced runs the block and records nothing`() =
        runTest {
            assertEquals("done", Untraced.stage(STAGE, { PASSED }) { "done" })
        }

    @Test
    fun `an error's ending holds the status and code of its reply`() {
        assertEquals(Ending.Failed(504, "upstream_timeout"), ProviderFailure.UpstreamTimeout.toEnding())
        assertEquals(Ending.Failed(404, "model_not_found"), ProviderFailure.ModelNotFound.toEnding())
    }

    @Test
    fun `an error with no code of its own falls back to its type`() {
        assertEquals(Ending.Failed(418, "invalid_request_error"), GatewayError.RejectedRequest(418).toEnding())
    }

    private companion object {
        val STAGE = Stage.Authentication(AuthScope.TEAM)
        val PASSED = StageResult(Ending.Passed)
    }
}
