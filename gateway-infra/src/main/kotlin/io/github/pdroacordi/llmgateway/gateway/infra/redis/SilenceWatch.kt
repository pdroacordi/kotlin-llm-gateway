package io.github.pdroacordi.llmgateway.gateway.infra.redis

import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/** A peer that vanished gives no answer at all for [most] after a timeout; a slow one gives late answers. */
internal class SilenceWatch(
    private val time: TimeSource,
    private val most: Duration,
) {
    private val since = AtomicReference<TimeMark?>()

    fun heard() {
        // The read first: a write on every answer would contend for nothing.
        if (since.get() != null) since.set(null)
    }

    /** True for one caller when the peer is to be given up; the watch then starts again. */
    fun timedOut(): Boolean {
        val first = since.get()
        if (first == null) {
            since.compareAndSet(null, time.markNow())
            return false
        }
        return first.elapsedNow() >= most && since.compareAndSet(first, null)
    }
}
