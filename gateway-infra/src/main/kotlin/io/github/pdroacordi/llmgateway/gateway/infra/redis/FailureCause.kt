package io.github.pdroacordi.llmgateway.gateway.infra.redis

import io.lettuce.core.RedisCommandExecutionException
import io.lettuce.core.RedisException
import java.io.IOException
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeoutException

enum class FailureCause {
    /** No connection, or it ended before the answer. */
    UNREACHABLE,

    /** No answer in time; the step may have been applied. */
    TIMEOUT,

    /** Redis answered that it cannot: out of memory, loading, a replica, a wrong password. */
    REFUSED,

    /** The script, or how its reply is read, is wrong. */
    BUG,
    ;

    internal companion object {
        fun of(failure: Exception): FailureCause =
            when (failure) {
                is TimeoutException -> TIMEOUT
                is RedisCommandExecutionException -> if (failure.isScriptError) BUG else REFUSED
                is RedisException, is IOException, is CancellationException -> UNREACHABLE
                else -> BUG
            }

        // Redis starts an error with its code, and has a code of its own for each state it can be in.
        private val RedisCommandExecutionException.isScriptError: Boolean
            get() = message.orEmpty().let { it.startsWith("ERR ") || it.startsWith("WRONGTYPE ") }
    }
}
