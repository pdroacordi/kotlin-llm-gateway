package io.github.pdroacordi.llmgateway.gateway.core.cost

import io.github.pdroacordi.llmgateway.gateway.core.chat.Deployment
import io.github.pdroacordi.llmgateway.gateway.core.chat.Usage
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

/** A [CallMeter] that prices [deployment] at [TestPrices.RATES] whatever the date, and keeps what it records. */
class TestMeter(
    private val deployment: Deployment,
) {
    private val price =
        TestPrices.price(1, PriceKey(deployment.provider, deployment.model, TestPrices.KEY.tier), from = Instant.EPOCH)
    private val catalog = PriceCatalog(listOf(price))
    private val calculator = CostCalculator { catalog }

    val sink = RecordingUsageSink()
    val meter = CallMeter(calculator, sink, Clock.fixed(ENDED_AT, ZoneOffset.UTC))

    fun costOf(usage: Usage): CallCost = calculator.cost(deployment, usage, ENDED_AT)

    companion object {
        val ENDED_AT: Instant = Instant.parse("2026-12-28T12:00:05Z")
    }
}
