package io.github.pdroacordi.llmgateway.gateway.core.cost

import io.github.pdroacordi.llmgateway.gateway.core.chat.BillingDetail
import io.github.pdroacordi.llmgateway.gateway.core.chat.ModelName
import io.github.pdroacordi.llmgateway.gateway.core.chat.StreamOutcome
import io.github.pdroacordi.llmgateway.gateway.core.chat.StreamSummary
import io.github.pdroacordi.llmgateway.gateway.core.chat.TokenCount
import io.github.pdroacordi.llmgateway.gateway.core.chat.Usage
import io.github.pdroacordi.llmgateway.gateway.core.error.ProviderFailure
import io.github.pdroacordi.llmgateway.gateway.core.json.JsonValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

/** One case per row of COST-02 section 5, "Which calls get a row". */
class CallMeterTest {
    private val sink = RecordingUsageSink()
    private var catalog: PriceCatalog? = PriceCatalog(listOf(PRICE))
    private val meter = CallMeter(CostCalculator { catalog }, sink, Clock.fixed(ENDED_AT, ZoneOffset.UTC))

    private fun summary(
        outcome: StreamOutcome,
        usage: Usage,
        started: Boolean,
    ) = StreamSummary(
        deployment = CALL.deployment,
        outcome = outcome,
        usage = usage,
        started = started,
        chunks = if (started) 1 else 0,
        responseId = null,
        responseModel = if (started) SERVED else null,
        finishReasons = emptyList(),
        timeToFirstChunk = null,
    )

    private fun event(
        outcome: CallOutcome,
        usage: Usage? = null,
        cost: CallCost = UNKNOWN,
        responseModel: ModelName? = null,
    ) = UsageEvent(CALL, outcome, responseModel, usage, cost, ENDED_AT)

    @Test
    fun `an answer with the provider's usage is priced, and the cost returned is the one recorded`() {
        val cost = meter.answered(CALL, USAGE, SERVED)

        assertEquals(PRICED, cost)
        assertEquals(listOf(event(CallOutcome.ANSWERED, USAGE, PRICED, SERVED)), sink.events)
    }

    @Test
    fun `an answer with omitted usage is priced as an estimate`() {
        meter.answered(CALL, ESTIMATE, SERVED)

        assertEquals(event(CallOutcome.ANSWERED, ESTIMATE, PRICED, SERVED), sink.only())
    }

    @ParameterizedTest
    @MethodSource("endings")
    fun `a stream with the provider's usage has its row, however it ended, even one that never started`(
        outcome: StreamOutcome,
        recorded: CallOutcome,
    ) {
        meter.streamed(CALL, summary(outcome, USAGE, started = true))
        meter.streamed(CALL, summary(outcome, USAGE, started = false))

        assertEquals(
            listOf(event(recorded, USAGE, PRICED, SERVED), event(recorded, USAGE, PRICED)),
            sink.events,
        )
    }

    @ParameterizedTest
    @MethodSource("endings")
    fun `a stream that started is priced as an estimate when the provider reported nothing`(
        outcome: StreamOutcome,
        recorded: CallOutcome,
    ) {
        meter.streamed(CALL, summary(outcome, ESTIMATE, started = true))

        assertEquals(event(recorded, ESTIMATE, PRICED, SERVED), sink.only())
    }

    @Test
    fun `a stream cancelled or crashed before its first chunk has a row with no tokens`() {
        meter.streamed(CALL, summary(StreamOutcome.Cancelled, ESTIMATE, started = false))
        meter.streamed(CALL, summary(StreamOutcome.Crashed, ESTIMATE, started = false))

        assertEquals(listOf(event(CallOutcome.CANCELLED), event(CallOutcome.CRASHED)), sink.events)
    }

    @Test
    fun `a stream refused before its first chunk has no row, although its estimate has input above 0`() {
        val refused = StreamOutcome.Failed(ProviderFailure.UpstreamRateLimited(null))
        assertTrue(ESTIMATE.inputTokens.value > 0)

        meter.streamed(CALL, summary(refused, ESTIMATE, started = false))

        assertTrue(sink.events.isEmpty()) { sink.events.toString() }
    }

    @Test
    fun `a stream that timed out before its first chunk has a row with no tokens`() {
        val timedOut = StreamOutcome.Failed(ProviderFailure.UpstreamTimeout)

        meter.streamed(CALL, summary(timedOut, ESTIMATE, started = false))

        assertEquals(event(CallOutcome.FAILED), sink.only())
    }

    @Test
    fun `a failure that may have been billed has a row with no tokens, and a refusal has none`() {
        meter.failed(CALL, ProviderFailure.UpstreamTimeout)
        meter.failed(CALL, ProviderFailure.UpstreamRateLimited(null))

        assertEquals(event(CallOutcome.FAILED), sink.only())
    }

    @Test
    fun `pricing a usage chunk records nothing`() {
        assertEquals(PRICED, meter.price(CALL, USAGE))

        assertTrue(sink.events.isEmpty())
    }

    @Test
    fun `the price is the one at the request's arrival, although a newer one started before the call ended`() {
        val newer = TestPrices.price(2, from = TestCalls.RECEIVED_AT.plusMillis(1), rates = DEARER)
        assertTrue(newer.effectiveFrom < ENDED_AT)
        catalog = PriceCatalog(listOf(PRICE, newer))

        meter.answered(CALL, USAGE, SERVED)

        assertEquals(PRICED, sink.only().cost)
        assertEquals(PRICED, meter.price(CALL, USAGE))
    }

    @Test
    fun `the provider's extra usage objects are not kept`() {
        val extras = JsonValue.Object(mapOf("prompt_tokens_details" to JsonValue.Object.EMPTY))

        meter.answered(CALL, USAGE.copy(extras = extras), SERVED)

        assertEquals(USAGE, sink.only().usage)
    }

    @ParameterizedTest
    @MethodSource("unkeepable")
    fun `a model name no price can have is recorded as unrecognised`(name: String) {
        val call = TestCalls.call(model = name)

        meter.answered(call, USAGE, ModelName(name))
        meter.failed(call, ProviderFailure.UpstreamTimeout)

        assertEquals(List(2) { "unrecognised" }, sink.events.map { it.call.deployment.model.value })
        assertEquals(
            "unrecognised",
            sink.events
                .first()
                .responseModel
                ?.value,
        )
        assertEquals(CallCost.Unpriced(UnpricedReason.NO_PRICE), sink.events.first().cost)
    }

    @Test
    fun `a name of 256 visible characters is kept`() {
        val name = "!".repeat(128) + "~".repeat(128)

        meter.answered(TestCalls.call(model = name), USAGE, ModelName(name))

        val event = sink.only()
        assertEquals(name, event.call.deployment.model.value)
        assertEquals(name, event.responseModel?.value)
    }

    @ParameterizedTest
    @MethodSource("reasons")
    fun `each reason the calculator gives reaches the event, with the tokens`(
        reason: UnpricedReason,
        usage: Usage,
        prices: List<ModelPrice>?,
    ) {
        catalog = prices?.let(::PriceCatalog)

        val cost = meter.answered(CALL, usage, null)

        assertEquals(CallCost.Unpriced(reason), cost)
        assertEquals(cost, sink.only().cost)
        assertEquals(usage, sink.only().usage)
    }

    @Test
    fun `every reason is tested here`() {
        val tested = reasons().map { it.get().first() as UnpricedReason } + UnpricedReason.USAGE_UNKNOWN

        assertEquals(UnpricedReason.entries.toSet(), tested.toSet())
    }

    @Test
    fun `metering records a cancellation once and rethrows it`() =
        runTest {
            val running =
                async(start = CoroutineStart.UNDISPATCHED) {
                    meter.metering(CALL) { awaitCancellation() }
                }
            running.cancel()

            assertThrows<CancellationException> { running.await() }
            assertEquals(event(CallOutcome.CANCELLED), sink.only())
        }

    @Test
    fun `metering records a bug once and rethrows it`() =
        runTest {
            val bug = assertThrows<IllegalStateException> { meter.metering(CALL) { error("a bug") } }

            assertEquals("a bug", bug.message)
            assertEquals(event(CallOutcome.CRASHED), sink.only())
        }

    @Test
    fun `metering adds nothing after an answer or a refusal`() =
        runTest {
            val cost = meter.metering(CALL) { meter.answered(CALL, USAGE, SERVED) }
            meter.metering(CALL) { meter.failed(CALL, ProviderFailure.ModelNotFound) }

            assertEquals(PRICED, cost)
            assertEquals(CallOutcome.ANSWERED, sink.only().outcome)
        }

    @Test
    fun `an event with no usage says so and names no model it never saw`() {
        meter.failed(CALL, ProviderFailure.UpstreamError)

        assertNull(sink.only().usage)
        assertNull(sink.only().responseModel)
    }

    private companion object {
        val CALL = TestCalls.call()
        val SERVED = ModelName("mock-claude-2026")
        val ENDED_AT: Instant = TestCalls.RECEIVED_AT.plusSeconds(5)
        val PRICE = TestPrices.price(1)
        val DEARER = Rates(TestPrices.rate("30"), TestPrices.rate("150"), null, null, null)
        val USAGE = Usage(TokenCount(100), TokenCount(40))
        val ESTIMATE = USAGE.copy(estimated = true)

        // 100 tokens at 3 USD per million and 40 at 15.
        val PRICED = CallCost.Priced(Cost(900_000_000), PRICE)
        val UNKNOWN = CallCost.Unpriced(UnpricedReason.USAGE_UNKNOWN)

        @JvmStatic
        fun endings(): List<Arguments> =
            listOf(
                Arguments.of(StreamOutcome.Completed, CallOutcome.ANSWERED),
                Arguments.of(StreamOutcome.Failed(ProviderFailure.UpstreamRateLimited(null)), CallOutcome.FAILED),
                Arguments.of(StreamOutcome.Cancelled, CallOutcome.CANCELLED),
                Arguments.of(StreamOutcome.Crashed, CallOutcome.CRASHED),
            )

        @JvmStatic
        fun unkeepable(): List<String> = listOf("a\u0000b", "a b", "m".repeat(257), "modèle")

        @JvmStatic
        fun reasons(): List<Arguments> {
            val prices = listOf(PRICE)
            val noCacheRate = listOf(TestPrices.price(1, rates = DEARER))

            fun billing(detail: BillingDetail) = USAGE.copy(billing = detail)
            return listOf(
                Arguments.of(UnpricedReason.CATALOG_NOT_LOADED, USAGE, null),
                Arguments.of(UnpricedReason.NO_PRICE, USAGE, emptyList<ModelPrice>()),
                Arguments.of(UnpricedReason.NO_RATE, USAGE.copy(cachedInputTokens = TokenCount(1)), noCacheRate),
                Arguments.of(
                    UnpricedReason.CACHE_TTL_UNKNOWN,
                    billing(BillingDetail(cacheWriteTokens = TokenCount(1))),
                    prices,
                ),
                Arguments.of(UnpricedReason.AUDIO_TOKENS, billing(BillingDetail(audioTokens = TokenCount(1))), prices),
                Arguments.of(
                    UnpricedReason.INCONSISTENT_USAGE,
                    USAGE.copy(cachedInputTokens = TokenCount(101)),
                    prices,
                ),
                Arguments.of(UnpricedReason.OVERFLOW, USAGE.copy(outputTokens = TokenCount(Long.MAX_VALUE)), prices),
            )
        }
    }
}
