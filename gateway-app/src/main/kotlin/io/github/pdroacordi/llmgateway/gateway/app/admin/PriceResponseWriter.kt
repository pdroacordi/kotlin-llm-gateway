package io.github.pdroacordi.llmgateway.gateway.app.admin

import io.github.pdroacordi.llmgateway.gateway.core.cost.ListedPrice
import io.github.pdroacordi.llmgateway.gateway.core.cost.RatePerToken
import io.github.pdroacordi.llmgateway.gateway.core.cost.Rates
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode

/** The reply shape of COST-01 section 4: the request's members, plus `id`, `created_at` and `in_effect`. */
internal class PriceResponseWriter(
    mapper: JsonMapper,
) {
    private val nodes = mapper.nodeFactory

    fun price(listed: ListedPrice): ObjectNode {
        val price = listed.price
        val tree =
            nodes
                .objectNode()
                .put("id", price.id.toString())
                .put(PriceMembers.PROVIDER, price.key.provider.value)
                .put(PriceMembers.MODEL, price.key.model.value)
                .put(PriceMembers.SERVICE_TIER, price.key.tier.value)
                .put(PriceMembers.ABOVE_INPUT_TOKENS, price.aboveInputTokens.value)
                .put(PriceMembers.EFFECTIVE_FROM, price.effectiveFrom.toString())
        tree.set(PriceMembers.RATES, rates(price.rates))
        return tree
            .put("created_at", price.createdAt.toString())
            .put("in_effect", listed.inEffect)
    }

    private fun rates(rates: Rates): ObjectNode =
        nodes
            .objectNode()
            .putRate(PriceMembers.INPUT, rates.input)
            .putRate(PriceMembers.OUTPUT, rates.output)
            .putRate(PriceMembers.CACHE_READ, rates.cacheRead)
            .putRate(PriceMembers.CACHE_WRITE, rates.cacheWrite)
            .putRate(PriceMembers.CACHE_WRITE_LONG, rates.cacheWriteLong)

    private fun ObjectNode.putRate(
        name: String,
        rate: RatePerToken?,
    ): ObjectNode = put(name, rate?.toUsdPerMillion())
}
