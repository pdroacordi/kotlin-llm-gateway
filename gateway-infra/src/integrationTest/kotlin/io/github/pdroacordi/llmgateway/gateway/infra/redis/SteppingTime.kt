package io.github.pdroacordi.llmgateway.gateway.infra.redis

import kotlin.time.Duration
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/** A mark is [step] older each time it is read, as if a command had taken that long since the last look. */
internal class SteppingTime(
    private val step: Duration,
) : TimeSource {
    override fun markNow(): TimeMark =
        object : TimeMark {
            private var reads = 0

            override fun elapsedNow(): Duration = step * ++reads
        }
}
