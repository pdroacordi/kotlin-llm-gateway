package io.github.pdroacordi.llmgateway.gateway.infra.otel

import io.github.pdroacordi.llmgateway.gateway.core.chat.Deployment
import io.github.pdroacordi.llmgateway.gateway.core.chat.Usage
import io.github.pdroacordi.llmgateway.gateway.core.error.ErrorCodes
import io.github.pdroacordi.llmgateway.gateway.core.trace.AuthScope
import io.github.pdroacordi.llmgateway.gateway.core.trace.Ending
import io.github.pdroacordi.llmgateway.gateway.core.trace.Generation
import io.github.pdroacordi.llmgateway.gateway.core.trace.ServerResult
import io.github.pdroacordi.llmgateway.gateway.core.trace.Stage
import io.github.pdroacordi.llmgateway.gateway.core.trace.StageResult
import io.opentelemetry.api.common.Attributes
import io.opentelemetry.api.common.AttributesBuilder
import io.opentelemetry.api.trace.SpanKind
import kotlin.time.DurationUnit

/** What a span says at its end. [failed] is the only status set, and never with a description. */
internal data class SpanFacts(
    val name: String,
    val attributes: Attributes,
    val failed: Boolean,
)

/** The only place that turns core's facts into names, attributes and a status (OBS-01 section 5, Spans). */
internal object SpanMapping {
    private const val SERVER_ERROR = 500
    private const val CLIENT_ERROR = 400
    private const val OTHER_METHOD = "_OTHER"
    private const val UNKNOWN_METHOD_NAME = "HTTP"
    private const val NO_FINISH_REASON = "error"
    private const val AUTH = "auth"
    private const val CHAT = "chat"
    private const val EMBEDDINGS = "embeddings"
    private val METHODS =
        setOf("GET", "HEAD", "POST", "PUT", "DELETE", "CONNECT", "OPTIONS", "TRACE", "PATCH", "QUERY")
    private val SCHEMES = setOf("http", "https")

    /** The name until the end, when the route is known. A path never becomes a name. */
    fun serverName(method: String): String = if (method in METHODS) method else UNKNOWN_METHOD_NAME

    fun server(
        method: String,
        scheme: String?,
        result: ServerResult,
    ): SpanFacts {
        val status = result.status
        val code = result.errorCode?.let(SafeLabel::of)
        // Below 400 an error code means that the failure came after commit.
        val failed = status != null && (status >= SERVER_ERROR || (code != null && status < CLIENT_ERROR))
        val attributes = Attributes.builder()
        attributes.put(HTTP_REQUEST_METHOD, if (method in METHODS) method else OTHER_METHOD)
        scheme?.lowercase()?.takeIf { it in SCHEMES }?.let { attributes.put(URL_SCHEME, it) }
        result.route?.let { attributes.put(HTTP_ROUTE, it) }
        status?.let { attributes.put(HTTP_RESPONSE_STATUS_CODE, it.toLong()) }
        result.requestId?.let { attributes.put(HTTP_RESPONSE_REQUEST_ID, listOf(it.toString())) }
        result.team?.let { attributes.put(LLMGW_TEAM_ID, it.toString()) }
        code?.let { attributes.put(LLMGW_ERROR_CODE, it) }
        if (failed) attributes.put(ERROR_TYPE, code ?: status.toString())
        if (result.disconnected) attributes.put(LLMGW_CLIENT_DISCONNECTED, true)
        val name = listOfNotNull(serverName(method), result.route).joinToString(" ")
        return SpanFacts(name, attributes.build(), failed)
    }

    fun kind(stage: Stage): SpanKind =
        when (stage) {
            is Stage.Authentication -> SpanKind.INTERNAL
            is Stage.Chat, is Stage.Embeddings -> SpanKind.CLIENT
        }

    /** The name until the end, when it is known whether the model may be named. */
    fun stageName(stage: Stage): String =
        when (stage) {
            is Stage.Authentication -> AUTH
            is Stage.Chat -> CHAT
            is Stage.Embeddings -> EMBEDDINGS
        }

    fun stage(
        stage: Stage,
        result: StageResult,
    ): SpanFacts =
        when (stage) {
            is Stage.Authentication -> authentication(stage, result.ending)
            is Stage.Chat -> chat(stage, result)
            is Stage.Embeddings -> modelCall(EMBEDDINGS, stage.deployment, result) { }
        }

    private fun authentication(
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
        val code = ending.code()
        code?.let { attributes.put(LLMGW_ERROR_CODE, it) }
        // A refused key is the stage working.
        val failed = ending is Ending.Crashed || (ending is Ending.Failed && ending.status >= SERVER_ERROR)
        if (failed) attributes.put(ERROR_TYPE, code)
        if (ending is Ending.Cancelled) attributes.put(LLMGW_CANCELLED, true)
        return SpanFacts(AUTH, attributes.build(), failed)
    }

    private fun chat(
        stage: Stage.Chat,
        result: StageResult,
    ): SpanFacts =
        modelCall(CHAT, stage.deployment, result) {
            if (stage.stream) put(GEN_AI_REQUEST_STREAM, true)
            result.generation?.let { chatGeneration(it) }
        }

    private fun modelCall(
        operation: String,
        deployment: Deployment,
        result: StageResult,
        more: AttributesBuilder.() -> Unit,
    ): SpanFacts {
        val attributes = Attributes.builder()
        attributes.put(GEN_AI_OPERATION_NAME, operation)
        attributes.put(GEN_AI_PROVIDER_NAME, deployment.provider.value)
        attributes.put(LLMGW_DEPLOYMENT_ID, deployment.id.value)
        val ending = result.ending
        // A name no provider knows is free text, and the likeliest place for a pasted key.
        val unknownModel = ending is Ending.Failed && ending.code == ErrorCodes.MODEL_NOT_FOUND
        val model = if (unknownModel) null else SafeLabel.of(deployment.model.value)
        model?.let { attributes.put(GEN_AI_REQUEST_MODEL, it) }
        result.generation?.let { generation ->
            generation.responseModel?.let { attributes.put(GEN_AI_RESPONSE_MODEL, SafeLabel.of(it.value)) }
            generation.usage?.let { attributes.usage(it) }
        }
        attributes.more()
        val code = ending.code()
        code?.let { attributes.put(ERROR_TYPE, it) }
        if (ending is Ending.Cancelled) attributes.put(LLMGW_CANCELLED, true)
        return SpanFacts(listOfNotNull(operation, model).joinToString(" "), attributes.build(), failed = code != null)
    }

    // Embeddings have no output tokens, and only a chat has an ID and reasons.
    private fun AttributesBuilder.chatGeneration(generation: Generation) {
        generation.responseId?.let { put(GEN_AI_RESPONSE_ID, SafeLabel.of(it)) }
        if (generation.finishReasons.isNotEmpty()) {
            val reasons =
                generation.finishReasons.map { reason ->
                    reason?.let { SafeLabel.of(it.value) }
                        ?: NO_FINISH_REASON
                }
            put(GEN_AI_RESPONSE_FINISH_REASONS, reasons)
        }
        generation.usage?.let { put(GEN_AI_USAGE_OUTPUT_TOKENS, it.outputTokens.value) }
        generation.timeToFirstChunk?.let {
            put(GEN_AI_RESPONSE_TIME_TO_FIRST_CHUNK, it.toDouble(DurationUnit.SECONDS))
        }
    }

    private fun AttributesBuilder.usage(usage: Usage) {
        put(GEN_AI_USAGE_INPUT_TOKENS, usage.inputTokens.value)
        usage.cachedInputTokens?.takeIf { it.value > 0 }?.let { put(GEN_AI_USAGE_CACHE_READ_INPUT_TOKENS, it.value) }
        if (usage.estimated) put(LLMGW_USAGE_ESTIMATED, true)
    }

    private fun Ending.code(): String? =
        when (this) {
            is Ending.Failed -> SafeLabel.of(code)
            Ending.Crashed -> ErrorCodes.INTERNAL_ERROR
            Ending.Passed, Ending.Cancelled -> null
        }
}
