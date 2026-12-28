package io.github.pdroacordi.llmgateway.gateway.app.request

import io.github.pdroacordi.llmgateway.gateway.app.trace.ServerSpan
import io.github.pdroacordi.llmgateway.gateway.core.request.ClientRequestId
import io.github.pdroacordi.llmgateway.gateway.core.request.RequestId
import io.github.pdroacordi.llmgateway.gateway.core.trace.RequestTrace
import io.github.pdroacordi.llmgateway.gateway.core.trace.Untraced
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * Per-request values, read in coroutine code as `currentCoroutineContext()[RequestContext]` and elsewhere from the
 * exchange attribute [ATTRIBUTE] (docs/knowledge/patterns/request-context-coroutine-element.md). [span] is null when
 * a filter runs with no server span around it, as in a unit test.
 */
class RequestContext(
    val requestId: RequestId,
    val clientRequestId: ClientRequestId?,
    val span: ServerSpan? = null,
) : AbstractCoroutineContextElement(Key) {
    /** For the stages of this request: their spans are children of [span]. */
    val trace: RequestTrace get() = span ?: Untraced

    companion object Key : CoroutineContext.Key<RequestContext> {
        const val ATTRIBUTE = "io.github.pdroacordi.llmgateway.gateway.app.request.RequestContext"
    }
}
