package io.github.pdroacordi.llmgateway.gateway.infra.redis

import io.lettuce.core.RedisCommandExecutionException
import io.lettuce.core.RedisException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.CompletableFuture

class OutcomeTest {
    private fun failed(failure: Throwable): Outcome<String> =
        Outcome.of(CompletableFuture.failedFuture<String>(failure)).join()

    @Test
    fun `a value and an error that Redis sent are answers`() {
        val answered = Outcome.of(CompletableFuture.completedFuture("value")).join()

        assertEquals("value", answered.getOrThrow())
        assertTrue(answered.isAnswer)
        assertTrue(failed(RedisCommandExecutionException("OOM")).isAnswer)
    }

    @Test
    fun `a connection that ended is no answer, and its failure is thrown as it was`() {
        val failure = RedisException("Connection disconnected")
        val wrapped = CompletableFuture.failedFuture<String>(failure).thenApply { it }

        listOf(failed(failure), Outcome.of(wrapped).join()).forEach { outcome ->
            assertFalse(outcome.isAnswer)
            assertSame(failure, assertThrows(RedisException::class.java) { outcome.getOrThrow() })
        }
    }

    @Test
    fun `its text holds nothing of the failure`() {
        assertFalse("127.0.0.1" in failed(RedisException("Unable to connect to 127.0.0.1")).toString())
    }
}
