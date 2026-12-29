package io.github.pdroacordi.llmgateway.gateway.infra.redis

import io.lettuce.core.RedisCommandExecutionException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.CompletionStage

/**
 * How a future ended, as a value: Reactor logs a failure that comes after the deadline, with its stack and message
 * (docs/knowledge/gotchas/mono-from-future-logs-a-failure-after-the-deadline.md).
 */
internal class Outcome<T : Any> private constructor(
    private val value: T?,
    val failure: Throwable?,
) {
    /** An error that Redis sent is an answer; a connection that ended is not. */
    val isAnswer: Boolean get() = failure == null || failure is RedisCommandExecutionException

    fun getOrThrow(): T {
        failure?.let { throw it }
        return checkNotNull(value) { "Redis answered nothing" }
    }

    companion object {
        fun <T : Any> of(stage: CompletionStage<T>): CompletableFuture<Outcome<T>> =
            stage
                .handle { value: T?, failure: Throwable? ->
                    Outcome(value, if (failure is CompletionException) failure.cause ?: failure else failure)
                }.toCompletableFuture()
    }
}
