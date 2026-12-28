package io.github.pdroacordi.llmgateway.gateway.app.trace

import io.github.pdroacordi.llmgateway.gateway.core.request.RequestId
import io.github.pdroacordi.llmgateway.gateway.core.team.TeamId
import io.github.pdroacordi.llmgateway.gateway.core.trace.RequestTrace
import io.github.pdroacordi.llmgateway.gateway.core.trace.ServerResult
import io.github.pdroacordi.llmgateway.gateway.core.trace.ServerTrace
import io.github.pdroacordi.llmgateway.gateway.core.trace.TraceId
import org.springframework.http.server.reactive.ServerHttpResponse
import org.springframework.web.reactive.HandlerMapping
import org.springframework.web.server.ServerWebExchange
import org.springframework.web.util.pattern.PathPattern

/**
 * One request's server span, and the facts it learns while the request runs. The filters, the handlers and the mapper
 * write them from different threads; [ServerSpanDecorator] reads them once, at the end.
 */
class ServerSpan(
    private val trace: ServerTrace,
) : RequestTrace by trace {
    @Volatile
    private var exchange: ServerWebExchange? = null

    @Volatile
    private var requestId: RequestId? = null

    @Volatile
    var team: TeamId? = null

    /** The ADR-015 code of an error reply, or of a failure after commit. */
    @Volatile
    var errorCode: String? = null

    val traceId: TraceId get() = trace.traceId

    fun attach(
        exchange: ServerWebExchange,
        requestId: RequestId,
    ) {
        this.exchange = exchange
        this.requestId = requestId
    }

    fun end(
        response: ServerHttpResponse,
        disconnected: Boolean,
    ) {
        val status = if (response.isCommitted) response.statusCode?.value() else null
        trace.end(ServerResult(status, route(), requestId, team, errorCode, disconnected))
    }

    // The matched pattern only: a raw path can hold a pasted key.
    private fun route(): String? {
        val pattern = exchange?.attributes?.get(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE) as? PathPattern
        return pattern?.patternString
    }
}
