package io.github.pdroacordi.llmgateway.gateway.app.ratelimit

import io.github.pdroacordi.llmgateway.gateway.app.auth.TeamContext
import io.github.pdroacordi.llmgateway.gateway.app.error.GatewayErrorException
import io.github.pdroacordi.llmgateway.gateway.app.request.RequestContext
import io.github.pdroacordi.llmgateway.gateway.core.error.GatewayError
import io.github.pdroacordi.llmgateway.gateway.core.ratelimit.Admission
import io.github.pdroacordi.llmgateway.gateway.core.ratelimit.TeamRateLimiter
import io.github.pdroacordi.llmgateway.gateway.core.trace.Ending
import io.github.pdroacordi.llmgateway.gateway.core.trace.Stage
import io.github.pdroacordi.llmgateway.gateway.core.trace.StageResult
import io.github.pdroacordi.llmgateway.gateway.core.trace.Untraced
import io.github.pdroacordi.llmgateway.gateway.core.trace.stage
import io.github.pdroacordi.llmgateway.gateway.core.trace.toEnding
import kotlinx.coroutines.currentCoroutineContext
import org.springframework.core.Ordered
import org.springframework.web.server.CoWebFilter
import org.springframework.web.server.CoWebFilterChain
import org.springframework.web.server.ServerWebExchange

/**
 * Counts every authenticated `/v1` call against its team's limits before the body is read (ADR-RL-01-004).
 * [TeamContext] is its scope, so there is no second path pattern to keep equal to auth's.
 */
class RateLimitWebFilter(
    private val limiter: TeamRateLimiter,
) : CoWebFilter(),
    Ordered {
    // Right after AuthWebFilter, which names the team.
    override fun getOrder(): Int = Ordered.HIGHEST_PRECEDENCE + 2

    override suspend fun filter(
        exchange: ServerWebExchange,
        chain: CoWebFilterChain,
    ) {
        val team = currentCoroutineContext()[TeamContext]?.team
        if (team != null && limiter.isLimited(team)) {
            val trace = currentCoroutineContext()[RequestContext]?.trace ?: Untraced
            val admission = trace.stage(Stage.RateLimit, ::stageResult) { limiter.admit(team) }
            // Before going on or throwing, so a stream, a handler's reply and the error mapper's all carry them.
            RateLimitHeaders.write(admission, exchange.response.headers)
            if (admission is Admission.Refused) throw GatewayErrorException(admission.error())
        }
        chain.filter(exchange)
    }

    private fun stageResult(admission: Admission): StageResult {
        val ending = if (admission is Admission.Refused) admission.error().toEnding() else Ending.Passed
        return StageResult(ending, admission = admission)
    }

    private fun Admission.Refused.error(): GatewayError = GatewayError.RateLimited(by, retryAfter)
}
