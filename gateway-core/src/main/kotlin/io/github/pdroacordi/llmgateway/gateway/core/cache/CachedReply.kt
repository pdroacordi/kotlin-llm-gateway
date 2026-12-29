package io.github.pdroacordi.llmgateway.gateway.core.cache

import io.github.pdroacordi.llmgateway.gateway.core.chat.ChatChoice
import io.github.pdroacordi.llmgateway.gateway.core.chat.ChatCompletion
import io.github.pdroacordi.llmgateway.gateway.core.chat.Deployment
import io.github.pdroacordi.llmgateway.gateway.core.chat.FinishReason
import io.github.pdroacordi.llmgateway.gateway.core.chat.ProviderResult
import io.github.pdroacordi.llmgateway.gateway.core.chat.Usage
import io.github.pdroacordi.llmgateway.gateway.core.json.JsonValue
import java.time.Instant

/** Never holds the prompt. [deployment] is the one that answered. */
data class CachedReply(
    val deployment: Deployment,
    val completion: ChatCompletion,
    val usage: Usage,
    val storedAt: Instant,
)

/** Why a completed call's reply was not offered to the store, though the client did not ask for that. */
enum class NotStored {
    /** A choice is cut, filtered, empty, or ended for a reason this gateway does not know. */
    INCOMPLETE,
    REFUSAL,

    /** An estimate would be replayed as if the provider had reported it. */
    USAGE_UNKNOWN,

    /** Not the provider and model the key names. */
    OTHER_MODEL,

    /** The team's cache was turned off during the call. */
    TURNED_OFF,
}

/** Null: the reply is whole, so it may answer again. */
internal fun ProviderResult.Completed.unstorable(): NotStored? =
    when {
        !endKnown || completion.choices.isEmpty() || completion.choices.any { !it.isComplete() } -> NotStored.INCOMPLETE
        completion.choices.any { it.isRefusal() } -> NotStored.REFUSAL
        usage == null || usage.estimated -> NotStored.USAGE_UNKNOWN
        else -> null
    }

private val STOP = FinishReason("stop")
private val TOOL_CALLS = FinishReason("tool_calls")

private fun ChatChoice.isComplete(): Boolean =
    finishReason == TOOL_CALLS || (finishReason == STOP && !message.content.isNullOrEmpty())

private fun ChatChoice.isRefusal(): Boolean = (message.extras.members["refusal"] ?: JsonValue.Null) != JsonValue.Null
