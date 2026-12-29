package io.github.pdroacordi.llmgateway.gateway.app.admin

import io.github.pdroacordi.llmgateway.gateway.app.error.GatewayErrorException
import io.github.pdroacordi.llmgateway.gateway.core.cache.CacheTtl
import io.github.pdroacordi.llmgateway.gateway.core.error.GatewayError
import io.github.pdroacordi.llmgateway.gateway.core.error.GatewayError.InvalidRequest
import io.github.pdroacordi.llmgateway.gateway.core.error.TeamStoreFailure
import io.github.pdroacordi.llmgateway.gateway.core.ratelimit.RequestsPerMinute
import io.github.pdroacordi.llmgateway.gateway.core.ratelimit.TeamLimits
import io.github.pdroacordi.llmgateway.gateway.core.ratelimit.TokensPerMinute
import io.github.pdroacordi.llmgateway.gateway.core.team.PageRequest
import io.github.pdroacordi.llmgateway.gateway.core.team.ResourceName
import io.github.pdroacordi.llmgateway.gateway.core.team.TeamId
import io.github.pdroacordi.llmgateway.gateway.core.team.TeamKeyId
import org.springframework.web.reactive.function.server.ServerRequest
import tools.jackson.databind.node.ObjectNode
import java.time.Instant
import kotlin.jvm.optionals.getOrNull
import kotlin.uuid.Uuid

/** The validation tables of GW-04, RL-01 and CACHE-01, section 4 of each. No failure quotes a value. */
internal object AdminRequestReader {
    data class NewKey(
        val name: ResourceName,
        val expiresAt: Instant?,
    )

    private const val NAME = "name"
    private const val EXPIRES_AT = "expires_at"

    fun teamName(body: ObjectNode): ResourceName {
        body.refuseOtherMembers(setOf(NAME))
        return name(body)
    }

    fun newKey(body: ObjectNode): NewKey {
        body.refuseOtherMembers(setOf(NAME, EXPIRES_AT))
        return NewKey(
            name = name(body),
            expiresAt = body.get(EXPIRES_AT).instantOrNull(GatewayError.InvalidRequest.expiresAtInvalid),
        )
    }

    fun limits(body: ObjectNode): TeamLimits {
        body.refuseOtherMembers(setOf(REQUESTS_PER_MINUTE, TOKENS_PER_MINUTE))
        val requests =
            integerOrNull(
                body,
                REQUESTS_PER_MINUTE,
                RequestsPerMinute.MAX.toLong(),
                InvalidRequest.requestsPerMinuteInvalid,
            )
        val tokens =
            integerOrNull(body, TOKENS_PER_MINUTE, TokensPerMinute.MAX, InvalidRequest.tokensPerMinuteInvalid)
        return TeamLimits(requests?.let { RequestsPerMinute(it.toInt()) }, tokens?.let(::TokensPerMinute))
    }

    fun cacheTtl(body: ObjectNode): CacheTtl? {
        body.refuseOtherMembers(setOf(TTL_SECONDS))
        val seconds =
            integerOrNull(body, TTL_SECONDS, CacheTtl.MAX_SECONDS.toLong(), InvalidRequest.cacheTtlSecondsInvalid)
        return seconds?.let { CacheTtl(it.toInt()) }
    }

    // Null only when the member is JSON null: a missing one could lift a limit or empty a setting in silence.
    private fun integerOrNull(
        body: ObjectNode,
        name: String,
        maximum: Long,
        invalid: InvalidRequest,
    ): Long? {
        val node = body.get(name) ?: throw GatewayErrorException(invalid)
        if (node.isNull) return null
        val value = node.takeIf { it.isIntegralNumber && it.canConvertToLong() }?.longValue()
        return value?.takeIf { it in 1..maximum } ?: throw GatewayErrorException(invalid)
    }

    fun page(request: ServerRequest): PageRequest {
        val limit = request.queryParam("limit").getOrNull()?.let(::limit) ?: PageRequest.DEFAULT_LIMIT
        val after =
            request.queryParam("after").getOrNull()?.let {
                Uuid.parseOrNull(it) ?: throw GatewayErrorException(GatewayError.InvalidRequest.afterInvalid)
            }
        return PageRequest(limit, after)
    }

    // A path value that is not a UUID cannot exist, so it is that resource's 404.
    fun teamId(
        request: ServerRequest,
        absent: TeamStoreFailure = TeamStoreFailure.TeamNotFound,
    ): TeamId = TeamId(Uuid.parseOrNull(request.pathVariable("teamId")) ?: throw GatewayErrorException(absent))

    fun keyId(request: ServerRequest): TeamKeyId =
        TeamKeyId(
            Uuid.parseOrNull(request.pathVariable("keyId"))
                ?: throw GatewayErrorException(TeamStoreFailure.KeyNotFound),
        )

    private fun name(body: ObjectNode): ResourceName {
        val node = body.get(NAME)
        val name = if (node != null && node.isString) ResourceName.parseOrNull(node.stringValue()) else null
        return name ?: throw GatewayErrorException(GatewayError.InvalidRequest.nameInvalid)
    }

    private fun limit(text: String): Int =
        text.toIntOrNull()?.takeIf { it in 1..PageRequest.MAX_LIMIT }
            ?: throw GatewayErrorException(GatewayError.InvalidRequest.limitInvalid)
}
