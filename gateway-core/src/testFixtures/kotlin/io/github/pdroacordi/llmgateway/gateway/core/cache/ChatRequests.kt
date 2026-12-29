package io.github.pdroacordi.llmgateway.gateway.core.cache

import io.github.pdroacordi.llmgateway.gateway.core.chat.ChatMessage
import io.github.pdroacordi.llmgateway.gateway.core.chat.ChatRequest
import io.github.pdroacordi.llmgateway.gateway.core.chat.ContentPart
import io.github.pdroacordi.llmgateway.gateway.core.chat.MessageContent
import io.github.pdroacordi.llmgateway.gateway.core.chat.ModelName
import io.github.pdroacordi.llmgateway.gateway.core.chat.Role
import io.github.pdroacordi.llmgateway.gateway.core.json.JsonValue
import kotlin.random.Random

/**
 * Generated chat requests, every single change of one, and rewrites that change nothing (CACHE-01 section 8). With
 * [translatable] a request has only what the Anthropic adapter accepts.
 */
class ChatRequests(
    private val random: Random,
    private val translatable: Boolean = false,
) {
    private var ids = 0

    fun next(): ChatRequest =
        ChatRequest(
            MODEL,
            List(random.nextInt(1, 4)) { message(first = it == 0) },
            if (translatable) translatableExtras() else members(REQUEST_NAMES, 5),
        )

    private fun message(first: Boolean): ChatMessage {
        if (translatable) {
            // A conversation with no message but the system's is refused.
            val role = if (!first && random.nextInt(4) == 0) "system" else "user"
            return ChatMessage(Role(role), content(opaque = false))
        }
        return ChatMessage(Role(ROLES.random(random)), content(opaque = true), members(MESSAGE_NAMES, 3))
    }

    private fun content(opaque: Boolean): MessageContent? =
        when (random.nextInt(if (opaque) 3 else 2)) {
            0 -> MessageContent.Text("t${text()}")
            1 -> MessageContent.Parts(List(random.nextInt(1, 4)) { part(opaque) })
            else -> null
        }

    private fun part(opaque: Boolean): ContentPart =
        when {
            !opaque -> ContentPart.Text("p${text()}")
            random.nextInt(3) == 0 -> ContentPart.Opaque(value(2))
            else -> ContentPart.Text(text(), members(PART_NAMES, 2))
        }

    private fun translatableExtras(): JsonValue.Object {
        val pool =
            listOf(
                "temperature" to JsonValue.Number(NUMBERS.random(random)),
                "top_p" to JsonValue.Number(NUMBERS.random(random)),
                "max_tokens" to JsonValue.Number(random.nextInt(1, 900).toString()),
                "stop" to JsonValue.Text("s${text()}"),
                "tools" to JsonValue.Array(List(random.nextInt(1, 3)) { tool() }),
            )
        return JsonValue.Object(pool.shuffled(random).take(random.nextInt(pool.size + 1)).toMap())
    }

    private fun tool(): JsonValue =
        obj(
            "type" to JsonValue.Text("function"),
            "function" to
                obj(
                    "name" to JsonValue.Text("f${random.nextInt(100)}"),
                    "description" to JsonValue.Text(text()),
                    "parameters" to members(NESTED_NAMES, 4, depth = 2),
                ),
        )

    private fun members(
        names: List<String>,
        most: Int,
        depth: Int = 3,
    ): JsonValue.Object =
        JsonValue.Object(names.shuffled(random).take(random.nextInt(most + 1)).associateWith { value(depth) })

    fun value(depth: Int): JsonValue =
        when (random.nextInt(if (depth == 0) 4 else 7)) {
            0 -> JsonValue.Null
            1 -> JsonValue.Bool(random.nextBoolean())
            2 -> JsonValue.Number(NUMBERS.random(random))
            3 -> JsonValue.Text(text())
            4 -> JsonValue.Array(List(random.nextInt(4)) { value(depth - 1) })
            else -> members(NESTED_NAMES, 4, depth - 1)
        }

    private fun text(): String = List(random.nextInt(6)) { CHARACTERS.random(random) }.joinToString("")

    /** The same request built anew, with the members of the three sorted levels in another order. */
    fun shuffled(request: ChatRequest): ChatRequest =
        request.copy(
            messages =
                request.messages.map { message ->
                    val content = message.content
                    message.copy(
                        content =
                            if (content is MessageContent.Parts) {
                                MessageContent.Parts(content.parts.map(::shuffled))
                            } else {
                                content
                            },
                        extras = shuffled(message.extras),
                    )
                },
            extras = shuffled(request.extras),
        )

    private fun shuffled(part: ContentPart): ContentPart =
        if (part is ContentPart.Text) part.copy(extras = shuffled(part.extras)) else part

    fun shuffled(members: JsonValue.Object): JsonValue.Object =
        JsonValue.Object(
            members.members.entries
                .map { it.key to it.value }
                .shuffled(random)
                .toMap(),
        )

    /** [request] with excluded members added, each with a value never used before. */
    fun retagged(request: ChatRequest): ChatRequest {
        ids += 1
        val tags = EXCLUDED.filter { random.nextBoolean() }.associateWith { JsonValue.Text("$it-$ids") }
        return shuffled(request.copy(extras = JsonValue.Object(request.extras.members + tags)))
    }

    fun changed(request: ChatRequest): Change = changes(request).random(random)

    /** One change: [what] is for the message of a failed test. */
    class Change(
        val what: String,
        private val make: () -> ChatRequest,
    ) {
        fun apply(): ChatRequest = make()
    }

    private fun changes(request: ChatRequest): List<Change> =
        listOf(Change("a longer model name") { request.copy(model = ModelName(request.model.value + "x")) }) +
            request.extras.changes(ordered = false).map { change ->
                Change("request ${change.what}") { request.copy(extras = change.make()) }
            } +
            listChanges(request.messages, ::messageChanges).map { change ->
                Change("messages ${change.what}") { request.copy(messages = change.make()) }
            }

    private fun messageChanges(message: ChatMessage): List<Edit<ChatMessage>> =
        listOf(Edit("role") { message.copy(role = Role(message.role.value + "x")) }) +
            message.extras.changes(ordered = false).map { edit ->
                Edit(edit.what) { message.copy(extras = edit.make()) }
            } +
            contentChanges(message.content).map { edit -> Edit(edit.what) { message.copy(content = edit.make()) } }

    private fun contentChanges(content: MessageContent?): List<Edit<MessageContent?>> =
        when (content) {
            null -> {
                listOf(
                    Edit("null to an empty text") { MessageContent.Text("") },
                    Edit("null to no parts") { MessageContent.Parts(emptyList()) },
                )
            }

            is MessageContent.Text -> {
                textChanges(content.text).map { edit -> Edit(edit.what) { MessageContent.Text(edit.make()) } } +
                    Edit<MessageContent?>("text to one part") {
                        MessageContent.Parts(listOf(ContentPart.Text(content.text)))
                    } +
                    Edit("text to null") { null }
            }

            is MessageContent.Parts -> {
                listChanges(content.parts, ::partChanges).map { edit ->
                    Edit("parts ${edit.what}") { MessageContent.Parts(edit.make()) }
                }
            }
        }

    private fun partChanges(part: ContentPart): List<Edit<ContentPart>> =
        when (part) {
            is ContentPart.Text -> {
                textChanges(part.text).map { edit -> Edit(edit.what) { part.copy(text = edit.make()) } } +
                    part.extras.changes(ordered = false).map { edit ->
                        Edit(edit.what) { part.copy(extras = edit.make()) }
                    }
            }

            is ContentPart.Opaque -> {
                part.part.changes().map { edit -> Edit(edit.what) { ContentPart.Opaque(edit.make()) } }
            }
        }

    private class Edit<out T>(
        val what: String,
        val make: () -> T,
    )

    private fun <T> listChanges(
        items: List<T>,
        inside: (T) -> List<Edit<T>>,
    ): List<Edit<List<T>>> {
        val within =
            items.flatMapIndexed { at, item ->
                inside(item).map { edit -> Edit("[$at] ${edit.what}") { items.replaced(at, edit.make()) } }
            }
        val swaps =
            items.indices.drop(1).filter { items[it - 1] != items[it] }.map { at ->
                Edit("[$at] swapped") { items.replaced(at, items[at - 1]).replaced(at - 1, items[at]) }
            }
        val repeats = items.indices.map { at -> Edit("[$at] repeated") { items + items[at] } }
        val removals =
            items.indices.filter { items.size > 1 }.map { at ->
                Edit("[$at] removed") { items.filterIndexed { index, _ -> index != at } }
            }
        return within + swaps + repeats + removals
    }

    private fun <T> List<T>.replaced(
        at: Int,
        item: T,
    ): List<T> = mapIndexed { index, old -> if (index == at) item else old }

    private fun textChanges(text: String): List<Edit<String>> =
        text.indices.map { at ->
            Edit("a character changed") {
                text.replaceRange(at, at + 1, if (text[at] == 'Q') "R" else "Q")
            }
        } + Edit("a character added") { text + "Q" }

    private fun JsonValue.changes(): List<Edit<JsonValue>> =
        when (this) {
            JsonValue.Null -> {
                listOf(
                    Edit("null to false") { JsonValue.Bool(false) },
                    Edit("null to a text") { JsonValue.Text("null") },
                    Edit("null to an object") { JsonValue.Object.EMPTY },
                )
            }

            is JsonValue.Bool -> {
                listOf(Edit("boolean") { JsonValue.Bool(!value) }, Edit("boolean to null") { JsonValue.Null })
            }

            is JsonValue.Number -> {
                listOf(
                    Edit("another number") { JsonValue.Number("1$literal".replace("1-", "-1")) },
                    Edit("the same number, another literal") {
                        JsonValue.Number(if ('.' in literal) literal + "0" else "$literal.0")
                    },
                    Edit("number to text") { JsonValue.Text(literal) },
                )
            }

            is JsonValue.Text -> {
                textChanges(value).map { edit -> Edit(edit.what) { JsonValue.Text(edit.make()) } } +
                    Edit("text in an array") { JsonValue.Array(listOf(this)) }
            }

            is JsonValue.Array -> {
                listChanges(items) { it.changes() }.map { edit -> Edit(edit.what) { JsonValue.Array(edit.make()) } }
            }

            is JsonValue.Object -> {
                changes(ordered = true)
            }
        }

    private fun JsonValue.Object.changes(ordered: Boolean): List<Edit<JsonValue.Object>> {
        val entries = members.entries.map { it.key to it.value }
        val inside =
            entries.flatMapIndexed { at, (name, value) ->
                value.changes().map { edit -> Edit(".$name ${edit.what}") { entries.with(at, name to edit.make()) } } +
                    Edit(".$name removed") { JsonValue.Object(members - name) } +
                    Edit(".$name renamed") { entries.with(at, "$name-renamed" to value) } +
                    lifted(entries, at)
            }
        val swaps =
            entries.indices.drop(1).filter { ordered }.map { at ->
                Edit(".${entries[at].first} swapped with the member before it") {
                    JsonValue.Object(entries.replaced(at, entries[at - 1]).replaced(at - 1, entries[at]).toMap())
                }
            }
        return inside + swaps +
            Edit(".added null") { JsonValue.Object(members + ("added" to JsonValue.Null)) }
    }

    /** Each member of the object at [at], moved one level up. */
    private fun lifted(
        entries: List<Pair<String, JsonValue>>,
        at: Int,
    ): List<Edit<JsonValue.Object>> {
        val (name, value) = entries[at]
        val nested = (value as? JsonValue.Object)?.members.orEmpty()
        return nested.filterKeys { inner -> entries.none { it.first == inner } }.map { (inner, moved) ->
            Edit(".$name.$inner moved up") {
                JsonValue.Object(entries.with(at, name to JsonValue.Object(nested - inner)).members + (inner to moved))
            }
        }
    }

    private fun List<Pair<String, JsonValue>>.with(
        at: Int,
        member: Pair<String, JsonValue>,
    ): JsonValue.Object = JsonValue.Object(replaced(at, member).toMap())

    companion object {
        val MODEL = ModelName("mock-chat")

        /** The spec's list, not the encoder's, so the two check each other. */
        val EXCLUDED = listOf("metadata", "user", "safety_identifier", "prompt_cache_key")

        private val ROLES = listOf("system", "developer", "user", "assistant", "tool", "a-new-role")
        private val REQUEST_NAMES =
            listOf(
                "temperature",
                "seed",
                "n",
                "tools",
                "tool_choice",
                "response_format",
                "service_tier",
                "store",
                "prompt_cache_options",
                "a_new_member",
                "",
            )
        private val MESSAGE_NAMES = listOf("name", "tool_calls", "tool_call_id", "llmgw", "user", "metadata", "new")
        private val PART_NAMES = listOf("cache_control", "llmgw", "user", "new")
        private val NESTED_NAMES = listOf("a", "b", "c", "user", "metadata", "prompt_cache_key", "type", "")
        private val NUMBERS = listOf("0", "1", "-7", "1.0", "0.10", "0.7", "12345678901234567890")
        private val CHARACTERS =
            listOf("a", "b", " ", "\n", "\u0000", "é", "e\u0301", "\ud83d\ude00", "\ud83d", "\ude00")

        fun obj(vararg members: Pair<String, JsonValue>): JsonValue.Object = JsonValue.Object(members.toMap())
    }
}
