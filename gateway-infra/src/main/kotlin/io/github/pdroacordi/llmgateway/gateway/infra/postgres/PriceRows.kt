package io.github.pdroacordi.llmgateway.gateway.infra.postgres

import io.github.pdroacordi.llmgateway.gateway.core.chat.ModelName
import io.github.pdroacordi.llmgateway.gateway.core.chat.ProviderId
import io.github.pdroacordi.llmgateway.gateway.core.chat.ServiceTier
import io.github.pdroacordi.llmgateway.gateway.core.chat.TokenCount
import io.github.pdroacordi.llmgateway.gateway.core.cost.ModelPrice
import io.github.pdroacordi.llmgateway.gateway.core.cost.PriceId
import io.github.pdroacordi.llmgateway.gateway.core.cost.PriceKey
import io.github.pdroacordi.llmgateway.gateway.core.cost.RatePerToken
import io.github.pdroacordi.llmgateway.gateway.core.cost.Rates
import io.r2dbc.spi.Readable
import org.springframework.r2dbc.core.DatabaseClient
import java.time.Instant
import kotlin.uuid.toJavaUuid

// Between ModelPrice and the rows of V2__model_prices.sql.

internal fun DatabaseClient.GenericExecuteSpec.bindPrice(price: ModelPrice): DatabaseClient.GenericExecuteSpec =
    bind("id", price.id.value.toJavaUuid())
        .bind("provider", price.key.provider.value)
        .bind("model", price.key.model.value)
        .bind("service_tier", price.key.tier.value)
        .bind("above_input_tokens", price.aboveInputTokens.value)
        .bind("effective_from", price.effectiveFrom.stored())
        .bindRate("input_rate", price.rates.input)
        .bindRate("output_rate", price.rates.output)
        .bindRate("cache_read_rate", price.rates.cacheRead)
        .bindRate("cache_write_rate", price.rates.cacheWrite)
        .bindRate("cache_write_long_rate", price.rates.cacheWriteLong)
        .bind("created_at", price.createdAt.stored())

private fun DatabaseClient.GenericExecuteSpec.bindRate(
    name: String,
    rate: RatePerToken?,
): DatabaseClient.GenericExecuteSpec =
    if (rate == null) bindNull(name, Long::class.javaObjectType) else bind(name, rate.picoUsd)

internal fun Readable.price(): ModelPrice =
    ModelPrice(
        id = PriceId(uuid("id")),
        key = PriceKey(ProviderId(text("provider")), ModelName(text("model")), tier()),
        aboveInputTokens = TokenCount(required("above_input_tokens", Long::class.javaObjectType)),
        effectiveFrom = required("effective_from", Instant::class.java),
        rates =
            Rates(
                input = RatePerToken(required("input_rate", Long::class.javaObjectType)),
                output = RatePerToken(required("output_rate", Long::class.javaObjectType)),
                cacheRead = rateOrNull("cache_read_rate"),
                cacheWrite = rateOrNull("cache_write_rate"),
                cacheWriteLong = rateOrNull("cache_write_long_rate"),
            ),
        createdAt = required("created_at", Instant::class.java),
    )

private fun Readable.text(column: String): String = required(column, String::class.java)

private fun Readable.tier(): ServiceTier =
    checkNotNull(ServiceTier.parseOrNull(text("service_tier"))) { "A stored service tier is malformed" }

private fun Readable.rateOrNull(column: String): RatePerToken? =
    get(column, Long::class.javaObjectType)?.let(::RatePerToken)
