package io.github.pdroacordi.llmgateway.gateway.core.trace

import io.github.pdroacordi.llmgateway.gateway.core.chat.Deployment

/** What a span is about: typed facts, never an attribute name or a client's text (ADR-OBS-01-001). */
sealed interface Stage {
    data class Authentication(
        val scope: AuthScope,
    ) : Stage

    /** Only for a team that has a limit: without one nothing is asked or decided. */
    data object RateLimit : Stage

    /** Only when the store is asked: not for a team with the cache off, nor on a bypass. */
    data object CacheLookup : Stage

    data class Chat(
        val deployment: Deployment,
        val stream: Boolean,
    ) : Stage

    data class Embeddings(
        val deployment: Deployment,
    ) : Stage
}

enum class AuthScope { TEAM, ADMIN }
