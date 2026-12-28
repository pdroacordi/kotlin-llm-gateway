package io.github.pdroacordi.llmgateway.gateway.infra.otel

/**
 * The bound on a client's or provider's string that a span must hold: a model, a response ID, a finish reason or a
 * code. Anything that is not shaped like one becomes [OTHER], and so does one with a part that starts like a key, as in
 * `openai/sk-...`.
 */
internal object SafeLabel {
    const val OTHER = "_other"

    private val LABEL = Regex("[A-Za-z0-9][A-Za-z0-9._:/@+-]{0,127}")

    // At a boundary only: `task-large` is a name.
    private val KEY = Regex("(?<![A-Za-z0-9])(sk-|llmgw_)")

    fun of(value: String): String = if (LABEL.matches(value) && !KEY.containsMatchIn(value)) value else OTHER
}
