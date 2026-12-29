package io.github.pdroacordi.llmgateway.gateway.infra.cache

/** Why a reply offered to the cache was not known to be stored. */
enum class ReplyDrop {
    /** Larger than an entry may be. */
    TOO_LARGE,

    /** The store is slower than the replies arrive. */
    BUFFER_FULL,

    /** The team turned its cache off while the reply waited. */
    TURNED_OFF,

    /** It waited for as long as it was to live. */
    EXPIRED,

    /** The store did not confirm it, though it may have it. */
    FAILED,

    /** The process stopped, or the writer had. */
    SHUTDOWN,
}

/** Counts since the start: [offered] = [stored] + every [dropped] + [waiting], once nothing moves. */
data class ReplyWriteStats(
    val offered: Long,
    val stored: Long,
    val waiting: Long,
    val dropped: Map<ReplyDrop, Long>,
)
