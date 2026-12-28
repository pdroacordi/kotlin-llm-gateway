package io.github.pdroacordi.llmgateway.gateway.core.trace

import java.util.concurrent.CopyOnWriteArrayList

/** Keeps every span and every end of it, so a test sees one that ended twice or never. */
class RecordingTrace : RequestTrace {
    class Span(
        val stage: Stage,
    ) {
        val ends = CopyOnWriteArrayList<StageResult>()
    }

    val spans = CopyOnWriteArrayList<Span>()

    override fun begin(stage: Stage): StageSpan {
        val span = Span(stage).also { spans += it }
        return StageSpan { span.ends += it }
    }

    /** The result of the only span, which ended once. */
    fun onlyResult(): StageResult = spans.single().ends.single()
}
