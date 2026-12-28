package io.github.pdroacordi.llmgateway.gateway.infra.otel

import reactor.blockhound.BlockHound
import reactor.blockhound.integration.BlockHoundIntegration

/**
 * Ending a span signals the SDK's export worker through a one-slot queue, whose lock parks a thread that meets another
 * there. The lock guards one array slot and is never held across I/O, so only this call is allowed (OBS-01 claim P4).
 */
class SpanQueueBlockHoundIntegration : BlockHoundIntegration {
    override fun applyTo(builder: BlockHound.Builder) {
        builder.allowBlockingCallsInside("io.opentelemetry.sdk.trace.export.BatchSpanProcessor\$Worker", "addSpan")
    }
}
