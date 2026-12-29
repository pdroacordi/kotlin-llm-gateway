package io.github.pdroacordi.llmgateway.gateway.infra.otel

import io.github.pdroacordi.llmgateway.gateway.core.cache.CacheOutcome
import io.github.pdroacordi.llmgateway.gateway.core.error.ErrorCodes
import io.github.pdroacordi.llmgateway.gateway.core.ratelimit.Admission
import io.github.pdroacordi.llmgateway.gateway.core.ratelimit.LimitKind
import io.github.pdroacordi.llmgateway.gateway.core.trace.AuthScope
import io.github.pdroacordi.llmgateway.gateway.core.trace.Ending
import io.github.pdroacordi.llmgateway.gateway.core.trace.Stage
import io.github.pdroacordi.llmgateway.gateway.core.trace.StageResult
import io.opentelemetry.api.common.Attributes
import io.opentelemetry.api.common.AttributesBuilder

/** [SpanMapping] of the stages that call no provider: no OpenTelemetry convention names them. */
internal object OwnStageMapping {
    const val AUTH = "auth"
    const val RATE_LIMIT = "rate_limit"
    const val CACHE_LOOKUP = "cache_lookup"
    private const val SERVER_ERROR = 500

    fun authentication(
        stage: Stage.Authentication,
        ending: Ending,
    ): SpanFacts {
        val attributes = Attributes.builder()
        val scope =
            when (stage.scope) {
                AuthScope.TEAM -> "team"
                AuthScope.ADMIN -> "admin"
            }
        attributes.put(LLMGW_AUTH_SCOPE, scope)
        // A refused key is the stage working.
        val failed = ending is Ending.Crashed || (ending is Ending.Failed && ending.status >= SERVER_ERROR)
        attributes.ending(ending, failed)
        return SpanFacts(AUTH, attributes.build(), failed)
    }

    fun rateLimit(result: StageResult): SpanFacts {
        val attributes = Attributes.builder()
        val admission = result.admission
        admission?.outcome()?.let { attributes.put(LLMGW_RATE_LIMIT_OUTCOME, it) }
        if (admission is Admission.Refused) attributes.put(LLMGW_RATE_LIMIT_KIND, admission.by.label())
        // A refusal is the stage working, and an unchecked call goes on: neither is an error.
        val failed = result.ending is Ending.Crashed
        attributes.ending(result.ending, failed)
        return SpanFacts(RATE_LIMIT, attributes.build(), failed)
    }

    private fun Admission.outcome(): String? =
        when (this) {
            is Admission.Admitted -> "allowed"
            is Admission.Refused -> "refused"
            Admission.Unchecked -> "unchecked"
            Admission.Unlimited -> null
        }

    fun cacheLookup(result: StageResult): SpanFacts {
        val attributes = Attributes.builder()
        result.cache?.let { finding ->
            attributes.put(LLMGW_CACHE_OUTCOME, finding.outcome.label())
            finding.age?.let { attributes.put(LLMGW_CACHE_AGE, it.inWholeSeconds) }
        }
        // Whatever the store answered, the call goes on.
        val failed = result.ending is Ending.Crashed
        attributes.ending(result.ending, failed)
        return SpanFacts(CACHE_LOOKUP, attributes.build(), failed)
    }

    private fun CacheOutcome.label(): String =
        when (this) {
            CacheOutcome.HIT -> "hit"
            CacheOutcome.MISS -> "miss"
            CacheOutcome.EXPIRED -> "expired"
            CacheOutcome.CORRUPT -> "corrupt"
            CacheOutcome.UNAVAILABLE -> "unavailable"
        }

    private fun LimitKind.label(): String =
        when (this) {
            LimitKind.REQUESTS -> "requests"
            LimitKind.TOKENS -> "tokens"
        }

    private fun AttributesBuilder.ending(
        ending: Ending,
        failed: Boolean,
    ) {
        val code = ending.code()
        code?.let { put(LLMGW_ERROR_CODE, it) }
        if (failed) put(ERROR_TYPE, code)
        if (ending is Ending.Cancelled) put(LLMGW_CANCELLED, true)
    }
}

internal fun Ending.code(): String? =
    when (this) {
        is Ending.Failed -> SafeLabel.of(code)
        Ending.Crashed -> ErrorCodes.INTERNAL_ERROR
        Ending.Passed, Ending.Cancelled -> null
    }
