package io.github.pdroacordi.llmgateway.gateway.infra.ledger

enum class LossReason(
    /** As the log lines name it. */
    val label: String,
) {
    BUFFER_FULL("buffer_full"),

    /** It came after `close()`. */
    CLOSED("closed"),

    /** The ledger refused this event alone. */
    REFUSED("refused"),

    /** Still unwritten when the writer ended, which is the shutdown timeout unless an `Error` ended it. */
    SHUTDOWN("shutdown"),
}

/** Counts since the start. At rest, [recorded] = [written] + [duplicates] + [waiting] + every loss. */
data class UsageSinkStats(
    val recorded: Long,
    val written: Long,
    /** Events the ledger already had: a retry after a timeout, or two calls that shared an index, which is a bug. */
    val duplicates: Long,
    val waiting: Long,
    val lost: Map<LossReason, Long>,
)
