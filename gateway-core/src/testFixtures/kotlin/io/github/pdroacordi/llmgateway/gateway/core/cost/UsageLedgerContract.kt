package io.github.pdroacordi.llmgateway.gateway.core.cost

import io.github.pdroacordi.llmgateway.gateway.core.chat.BillingDetail
import io.github.pdroacordi.llmgateway.gateway.core.chat.ModelName
import io.github.pdroacordi.llmgateway.gateway.core.chat.ServiceTier
import io.github.pdroacordi.llmgateway.gateway.core.chat.TokenCount
import io.github.pdroacordi.llmgateway.gateway.core.chat.Usage
import io.github.pdroacordi.llmgateway.gateway.core.team.StoreResult
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * What every caller of [UsageLedgerPort] relies on, run against the fake and the real adapter. `runBlocking`:
 * `runTest`'s virtual time would fire the deadline of a real adapter.
 */
abstract class UsageLedgerContract {
    /** An empty ledger, created once per test. */
    protected abstract fun ledger(): UsageLedgerPort

    /** Every row of [ledger], in any order. */
    protected abstract fun rows(): List<LedgerRow>

    private val ledger: UsageLedgerPort by lazy { ledger() }

    protected fun append(vararg events: UsageEvent): Int =
        when (val result = runBlocking { ledger.append(events.toList()) }) {
            is StoreResult.Ok -> result.value
            is StoreResult.Failed -> error("Expected Ok, got ${result.error}")
        }

    protected fun assertStored(vararg events: UsageEvent) {
        assertEquals(events.map { it.toLedgerRow() }.toSet(), rows().toSet())
        assertEquals(events.size, rows().size)
    }

    @Test
    fun `a priced event with every column comes back as stored`() {
        val billing = BillingDetail(TokenCount(30), TokenCount(10), TokenCount(5), ServiceTier.reported("priority"))
        val usage = Usage(TokenCount(100), TokenCount(40), TokenCount(20), estimated = false, billing = billing)
        val event = TestEvents.priced(1).copy(usage = usage)

        assertEquals(1, append(event))

        assertStored(event)
    }

    @Test
    fun `an optional column can be null while its neighbours are not`() {
        val event = TestEvents.priced(1)
        val billing = BillingDetail(cacheWriteTokens = TokenCount(3))
        val noSplit = Usage(TokenCount(9), TokenCount(0), estimated = true, billing = billing)

        assertEquals(1, append(event.copy(responseModel = null, usage = noSplit)))

        assertStored(event.copy(responseModel = null, usage = noSplit))
    }

    @Test
    fun `an unpriced event keeps its tokens and each reason, and one with no usage has neither tokens nor tier`() {
        val unpriced =
            UnpricedReason.entries.filter { it != UnpricedReason.USAGE_UNKNOWN }.mapIndexed { index, reason ->
                TestEvents.priced(index + 1L).copy(cost = CallCost.Unpriced(reason))
            }
        val events = unpriced + TestEvents.unknown(100)

        assertEquals(events.size, append(*events.toTypedArray()))

        assertStored(*events.toTypedArray())
    }

    @Test
    fun `every operation and outcome is kept`() {
        val events =
            CallOutcome.entries.mapIndexed { index, outcome ->
                TestEvents.priced(index + 1L).copy(outcome = outcome)
            } + TestEvents.priced(50).copy(call = TestCalls.call(50, operation = CallOperation.EMBEDDINGS))

        append(*events.toTypedArray())

        assertStored(*events.toTypedArray())
    }

    @Test
    fun `the largest numbers fit`() {
        val most = TokenCount(Long.MAX_VALUE)
        val usage = Usage(most, most, most, billing = BillingDetail(most, most, most))
        val event = TestEvents.priced(1).copy(usage = usage, cost = TestEvents.cost(Long.MAX_VALUE))

        append(event)

        assertStored(event)
    }

    @Test
    fun `the same event twice in one append is one row`() {
        val event = TestEvents.priced(1)

        assertEquals(2, append(event, TestEvents.priced(2), event))

        assertStored(event, TestEvents.priced(2))
    }

    @Test
    fun `the same event in two appends is one row, and the count says so`() {
        val event = TestEvents.priced(1)

        assertEquals(1, append(event))
        assertEquals(0, append(event))
        assertEquals(1, append(event, TestEvents.priced(2)))

        assertStored(event, TestEvents.priced(2))
    }

    @Test
    fun `a second event with the same ID and other values changes nothing`() {
        val event = TestEvents.priced(1)
        append(event)

        assertEquals(0, append(TestEvents.unknown(1).copy(responseModel = ModelName("other"))))

        assertStored(event)
    }

    @Test
    fun `two calls of one request are two rows`() {
        val first = TestEvents.priced(1)
        val second = first.copy(call = TestCalls.call(1, index = 1))

        assertEquals(2, append(first, second))

        assertStored(first, second)
    }

    @Test
    fun `an empty batch adds nothing`() {
        assertEquals(0, append())

        assertStored()
    }

    @Test
    fun `500 events go in one append`() {
        val events = Array(500) { if (it % 2 == 0) TestEvents.priced(it + 1L) else TestEvents.unknown(it + 1L) }

        assertEquals(500, append(*events))

        assertStored(*events)
    }
}
