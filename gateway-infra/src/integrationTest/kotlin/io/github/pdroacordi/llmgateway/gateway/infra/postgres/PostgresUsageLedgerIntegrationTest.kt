package io.github.pdroacordi.llmgateway.gateway.infra.postgres

import io.github.pdroacordi.llmgateway.gateway.core.chat.ModelName
import io.github.pdroacordi.llmgateway.gateway.core.cost.LedgerRow
import io.github.pdroacordi.llmgateway.gateway.core.cost.TestCalls
import io.github.pdroacordi.llmgateway.gateway.core.cost.TestEvents
import io.github.pdroacordi.llmgateway.gateway.core.cost.UsageLedgerContract
import io.github.pdroacordi.llmgateway.gateway.core.cost.UsageLedgerPort
import io.github.pdroacordi.llmgateway.testsupport.SharedPostgres
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.dao.DataAccessException
import kotlin.time.Duration.Companion.seconds

class PostgresUsageLedgerIntegrationTest : UsageLedgerContract() {
    @BeforeEach
    fun empty() {
        TestPostgres.execute(DATABASE, "TRUNCATE usage_ledger")
    }

    override fun ledger(): UsageLedgerPort = PostgresUsageLedger(POOL, 5.seconds)

    override fun rows(): List<LedgerRow> = TestLedger.rows(DATABASE)

    // The driver sends an array as text, where each of these has a meaning (COST-02 claim U2).
    @Test
    fun `text that means something in an array literal is stored as it is`() {
        val names = listOf("NULL", "null", "a\"b", "a,b", "{a}", "a\\b", "'a'", "\"", "\\")
        val events =
            names.mapIndexed { index, name ->
                TestEvents
                    .priced(index + 1L)
                    .copy(call = TestCalls.call(index + 1L, model = name), responseModel = ModelName(name))
            } + TestEvents.unknown(100)

        append(*events.toTypedArray())

        assertStored(*events.toTypedArray())
    }

    @Test
    fun `one row the database refuses fails the whole batch and stores none of it`() {
        val refused = TestEvents.priced(2).copy(call = TestCalls.call(2, model = "a\u0000b"))

        assertThrows<DataAccessException> { append(TestEvents.priced(1), refused, TestEvents.priced(3)) }

        assertStored()
    }

    private companion object {
        val DATABASE = SharedPostgres.database("usage_ledger_contract").also { TestPostgres.migrate(it) }
        val POOL = TestPostgres.pool(DATABASE)
    }
}
