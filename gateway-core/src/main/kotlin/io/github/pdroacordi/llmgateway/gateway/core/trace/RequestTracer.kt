package io.github.pdroacordi.llmgateway.gateway.core.trace

import io.github.pdroacordi.llmgateway.gateway.core.request.RequestId
import io.github.pdroacordi.llmgateway.gateway.core.team.TeamId
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive

/** W3C trace ID: 32 lowercase hex digits. Not the request ID (ADR-015). */
@JvmInline
value class TraceId(
    val value: String,
)

/** Opens the trace of one request. Neither blocks nor throws. */
interface RequestTracer {
    /** [traceparent] is the caller's, unverified: it can only become a link (ADR-023). */
    fun begin(
        method: String,
        scheme: String?,
        traceparent: String?,
    ): ServerTrace
}

/** What a stage needs. Its spans are children of the request's server span. */
interface RequestTrace {
    fun begin(stage: Stage): StageSpan
}

interface ServerTrace : RequestTrace {
    val traceId: TraceId

    /** The first call wins. */
    fun end(result: ServerResult)
}

fun interface StageSpan {
    /** The first call wins. Does not suspend: it can run in a cancelled coroutine. */
    fun end(result: StageResult)
}

/** For code that runs outside a request, such as a unit test that calls a filter directly. */
object Untraced : RequestTrace {
    override fun begin(stage: Stage): StageSpan = StageSpan { }
}

/**
 * [status] is null when nothing was committed. [errorCode] is the ADR-015 code of an error reply, or of a failure after
 * commit.
 */
data class ServerResult(
    val status: Int?,
    val route: String?,
    val requestId: RequestId?,
    val team: TeamId?,
    val errorCode: String?,
    val disconnected: Boolean,
)

/**
 * Runs [block] in a span of [stage] and ends it once, whatever [block] does. A non-local return from [block] would be
 * recorded as a crash. [result] must not throw: it runs after [block] succeeded, and its exception would replace the
 * value and record a crash.
 */
suspend inline fun <T> RequestTrace.stage(
    stage: Stage,
    result: (T) -> StageResult,
    block: () -> T,
): T {
    val span = begin(stage)
    var ending: StageResult? = null
    try {
        return block().also { ending = result(it) }
    } finally {
        // Recorded, never caught: a cancellation and a bug both propagate unchanged.
        span.end(ending ?: StageResult(if (currentCoroutineContext().isActive) Ending.Crashed else Ending.Cancelled))
    }
}
