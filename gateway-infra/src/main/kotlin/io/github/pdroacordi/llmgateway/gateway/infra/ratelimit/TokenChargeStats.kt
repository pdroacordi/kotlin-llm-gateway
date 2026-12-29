package io.github.pdroacordi.llmgateway.gateway.infra.ratelimit

enum class ChargeLoss(
    /** As the log lines name it. */
    val label: String,
) {
    BUFFER_FULL("buffer_full"),

    /** The limiter did not confirm it. Never repeated, since it may have been applied (ADR-RL-01-002). */
    FAILED("failed"),

    /** It came after `close()`. */
    CLOSED("closed"),

    /** Still waiting when `close()` gave up. */
    SHUTDOWN("shutdown"),
}

/** Calls with tokens to charge, since the start. At rest, [recorded] = [charged] + [waiting] + every loss. */
data class TokenChargeStats(
    val recorded: Long,
    val charged: Long,
    val waiting: Long,
    val lost: Map<ChargeLoss, Long>,
)
