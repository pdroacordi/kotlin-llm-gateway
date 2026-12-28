package io.github.pdroacordi.llmgateway.gateway.app.admin

import io.github.pdroacordi.llmgateway.gateway.app.config.ProviderNames
import io.github.pdroacordi.llmgateway.gateway.app.error.GatewayErrorException
import io.github.pdroacordi.llmgateway.gateway.core.chat.ModelName
import io.github.pdroacordi.llmgateway.gateway.core.chat.ProviderId
import io.github.pdroacordi.llmgateway.gateway.core.chat.ServiceTier
import io.github.pdroacordi.llmgateway.gateway.core.chat.TokenCount
import io.github.pdroacordi.llmgateway.gateway.core.cost.NewPrice
import io.github.pdroacordi.llmgateway.gateway.core.cost.PriceKey
import io.github.pdroacordi.llmgateway.gateway.core.cost.RatePerToken
import io.github.pdroacordi.llmgateway.gateway.core.cost.Rates
import io.github.pdroacordi.llmgateway.gateway.core.error.GatewayError.InvalidRequest
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode

/** The validation table of COST-01 section 4. No failure quotes a value. */
internal object PriceRequestReader {
    private val MEMBERS =
        setOf(
            PriceMembers.PROVIDER,
            PriceMembers.MODEL,
            PriceMembers.SERVICE_TIER,
            PriceMembers.ABOVE_INPUT_TOKENS,
            PriceMembers.EFFECTIVE_FROM,
            PriceMembers.RATES,
        )
    private val RATE_MEMBERS =
        setOf(
            PriceMembers.INPUT,
            PriceMembers.OUTPUT,
            PriceMembers.CACHE_READ,
            PriceMembers.CACHE_WRITE,
            PriceMembers.CACHE_WRITE_LONG,
        )
    private const val MAX_THRESHOLD = 1_000_000_000L
    private val MODEL = Regex("[!-~]{1,256}")

    fun newPrice(body: ObjectNode): NewPrice {
        body.refuseOtherMembers(MEMBERS)
        val provider = provider(body)
        return NewPrice(
            key = PriceKey(provider, model(body), serviceTier(body, provider)),
            aboveInputTokens = threshold(body),
            effectiveFrom = body.get(PriceMembers.EFFECTIVE_FROM).instantOrNull(InvalidRequest.effectiveFromInvalid),
            rates = rates(body),
        )
    }

    private fun provider(body: ObjectNode): ProviderId =
        body.text(PriceMembers.PROVIDER)?.takeIf { it in ProviderNames.ALL }?.let(::ProviderId)
            ?: refuse(InvalidRequest.providerInvalid)

    private fun model(body: ObjectNode): ModelName =
        body.text(PriceMembers.MODEL)?.takeIf(MODEL::matches)?.let(::ModelName)
            ?: refuse(InvalidRequest.priceModelInvalid)

    private fun serviceTier(
        body: ObjectNode,
        provider: ProviderId,
    ): ServiceTier {
        if (!body.has(PriceMembers.SERVICE_TIER)) return ServiceTier.STANDARD
        val tier =
            body.text(PriceMembers.SERVICE_TIER)?.let(ServiceTier::parseOrNull)
                ?: refuse(InvalidRequest.serviceTierInvalid)
        // A price at `unrecognised` would charge every call whose tier nobody could read (ADR-024).
        val unbillable = tier == ServiceTier.UNRECOGNISED
        val alias = tier.value in ProviderNames.BASE_TIER_ALIASES[provider.value].orEmpty()
        return if (unbillable || alias) refuse(InvalidRequest.serviceTierNotBilled) else tier
    }

    private fun threshold(body: ObjectNode): TokenCount {
        val node = body.get(PriceMembers.ABOVE_INPUT_TOKENS) ?: return TokenCount(0)
        val count = node.takeIf { it.isIntegralNumber && it.canConvertToLong() }?.longValue()
        return count?.takeIf { it in 0..MAX_THRESHOLD }?.let(::TokenCount)
            ?: refuse(InvalidRequest.aboveInputTokensInvalid)
    }

    private fun rates(body: ObjectNode): Rates {
        val node = body.get(PriceMembers.RATES) as? ObjectNode ?: refuse(InvalidRequest.ratesRequired)
        node.refuseOtherMembers(RATE_MEMBERS)
        return Rates(
            input = rate(node, PriceMembers.INPUT),
            output = rate(node, PriceMembers.OUTPUT),
            cacheRead = optionalRate(node, PriceMembers.CACHE_READ),
            cacheWrite = optionalRate(node, PriceMembers.CACHE_WRITE),
            cacheWriteLong = optionalRate(node, PriceMembers.CACHE_WRITE_LONG),
        )
    }

    private fun optionalRate(
        rates: ObjectNode,
        name: String,
    ): RatePerToken? = if (rates.get(name)?.isNull != false) null else rate(rates, name)

    // A JSON number is refused: it may have passed through a float in the client (ADR-COST-01-003).
    private fun rate(
        rates: ObjectNode,
        name: String,
    ): RatePerToken = rates.text(name)?.let(RatePerToken::parseOrNull) ?: refuse(InvalidRequest.rateInvalid(name))

    private fun JsonNode.text(name: String): String? = get(name)?.takeIf { it.isString }?.stringValue()

    private fun refuse(error: InvalidRequest): Nothing = throw GatewayErrorException(error)
}
