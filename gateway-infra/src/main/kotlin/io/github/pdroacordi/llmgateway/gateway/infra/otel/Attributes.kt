package io.github.pdroacordi.llmgateway.gateway.infra.otel

import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.api.common.AttributeKey.booleanKey
import io.opentelemetry.api.common.AttributeKey.doubleKey
import io.opentelemetry.api.common.AttributeKey.longKey
import io.opentelemetry.api.common.AttributeKey.stringArrayKey
import io.opentelemetry.api.common.AttributeKey.stringKey

// Every attribute name. The gen_ai.* ones are pinned to semantic-conventions-genai v0.1.0, all in Development status:
// an upgrade changes this file, ADR-OBS-01-006 and the OBS-02 queries together.
internal val HTTP_REQUEST_METHOD: AttributeKey<String> = stringKey("http.request.method")
internal val HTTP_ROUTE: AttributeKey<String> = stringKey("http.route")
internal val HTTP_RESPONSE_STATUS_CODE: AttributeKey<Long> = longKey("http.response.status_code")
internal val HTTP_RESPONSE_REQUEST_ID: AttributeKey<List<String>> =
    stringArrayKey("http.response.header.x-request-id")
internal val URL_SCHEME: AttributeKey<String> = stringKey("url.scheme")
internal val ERROR_TYPE: AttributeKey<String> = stringKey("error.type")

internal val GEN_AI_OPERATION_NAME: AttributeKey<String> = stringKey("gen_ai.operation.name")
internal val GEN_AI_PROVIDER_NAME: AttributeKey<String> = stringKey("gen_ai.provider.name")
internal val GEN_AI_REQUEST_MODEL: AttributeKey<String> = stringKey("gen_ai.request.model")
internal val GEN_AI_REQUEST_STREAM: AttributeKey<Boolean> = booleanKey("gen_ai.request.stream")
internal val GEN_AI_RESPONSE_ID: AttributeKey<String> = stringKey("gen_ai.response.id")
internal val GEN_AI_RESPONSE_MODEL: AttributeKey<String> = stringKey("gen_ai.response.model")
internal val GEN_AI_RESPONSE_FINISH_REASONS: AttributeKey<List<String>> =
    stringArrayKey("gen_ai.response.finish_reasons")

// Seconds.
internal val GEN_AI_RESPONSE_TIME_TO_FIRST_CHUNK: AttributeKey<Double> =
    doubleKey("gen_ai.response.time_to_first_chunk")
internal val GEN_AI_USAGE_INPUT_TOKENS: AttributeKey<Long> = longKey("gen_ai.usage.input_tokens")
internal val GEN_AI_USAGE_OUTPUT_TOKENS: AttributeKey<Long> = longKey("gen_ai.usage.output_tokens")
internal val GEN_AI_USAGE_CACHE_READ_INPUT_TOKENS: AttributeKey<Long> =
    longKey("gen_ai.usage.cache_read.input_tokens")

internal val LLMGW_TEAM_ID: AttributeKey<String> = stringKey("llmgw.team.id")
internal val LLMGW_ERROR_CODE: AttributeKey<String> = stringKey("llmgw.error.code")
internal val LLMGW_CLIENT_DISCONNECTED: AttributeKey<Boolean> = booleanKey("llmgw.client.disconnected")
internal val LLMGW_AUTH_SCOPE: AttributeKey<String> = stringKey("llmgw.auth.scope")
internal val LLMGW_RATE_LIMIT_OUTCOME: AttributeKey<String> = stringKey("llmgw.rate_limit.outcome")
internal val LLMGW_RATE_LIMIT_KIND: AttributeKey<String> = stringKey("llmgw.rate_limit.kind")
internal val LLMGW_CACHE_OUTCOME: AttributeKey<String> = stringKey("llmgw.cache.outcome")

// Seconds.
internal val LLMGW_CACHE_AGE: AttributeKey<Long> = longKey("llmgw.cache.age")
internal val LLMGW_USAGE_ESTIMATED: AttributeKey<Boolean> = booleanKey("llmgw.usage.estimated")
internal val LLMGW_DEPLOYMENT_ID: AttributeKey<String> = stringKey("llmgw.deployment.id")
internal val LLMGW_CANCELLED: AttributeKey<Boolean> = booleanKey("llmgw.cancelled")
