package io.github.pdroacordi.llmgateway.gateway.infra.cache

import io.github.pdroacordi.llmgateway.gateway.core.cache.CachedReply
import io.github.pdroacordi.llmgateway.gateway.core.json.JsonValue

/** False only for a reply whose entry would have more than [most] bytes: each value counted has a byte or more. */
internal fun CachedReply.mayFitIn(most: Int): Boolean {
    val count = Count(most)
    completion.choices.forEach { choice ->
        count.add(choice.message.content?.length ?: 0)
        count.add(choice.message.extras)
        count.add(choice.extras)
    }
    count.add(completion.extras)
    count.add(usage.extras)
    return count.left >= 0
}

/** Stops at the limit, so an answer of any size costs no more than the largest entry to judge. */
private class Count(
    most: Int,
) {
    var left: Long = most.toLong()
        private set

    fun add(characters: Int) {
        left -= characters + 1
    }

    fun add(value: JsonValue) {
        if (left < 0) return
        when (value) {
            JsonValue.Null, is JsonValue.Bool -> {
                add(0)
            }

            is JsonValue.Number -> {
                add(value.literal.length)
            }

            is JsonValue.Text -> {
                add(value.value.length)
            }

            is JsonValue.Array -> {
                add(0)
                value.items.forEach(::add)
            }

            is JsonValue.Object -> {
                add(0)
                value.members.forEach { (name, member) ->
                    add(name.length)
                    add(member)
                }
            }
        }
    }
}
