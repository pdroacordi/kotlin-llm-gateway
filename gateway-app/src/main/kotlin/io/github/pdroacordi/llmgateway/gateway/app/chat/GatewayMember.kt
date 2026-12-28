package io.github.pdroacordi.llmgateway.gateway.app.chat

import io.github.pdroacordi.llmgateway.gateway.core.chat.ChatExtensions
import tools.jackson.databind.node.ObjectNode

private val OWN_NAMES = listOf(ChatExtensions.USAGE_ESTIMATED_MEMBER, ChatExtensions.COST_USD_MEMBER)

/**
 * Leaves one `llmgw` object in a body that already holds the provider's extras: what the provider put there, less the
 * gateway's own names, then the gateway's (COST-02 section 4).
 */
internal fun ObjectNode.withGatewayMember(
    estimated: Boolean = false,
    costUsd: String? = null,
): ObjectNode {
    val provider = get(ChatExtensions.MEMBER) as? ObjectNode
    // An upstream gateway's cost must not pass for ours.
    val dropped = OWN_NAMES.count { provider?.remove(it) != null }
    if (estimated || costUsd != null) {
        val member = provider ?: putObject(ChatExtensions.MEMBER)
        if (estimated) member.put(ChatExtensions.USAGE_ESTIMATED_MEMBER, true)
        costUsd?.let { member.put(ChatExtensions.COST_USD_MEMBER, it) }
    } else if (dropped > 0 && provider?.isEmpty == true) {
        remove(ChatExtensions.MEMBER)
    }
    return this
}
