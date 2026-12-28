package io.github.pdroacordi.llmgateway.gateway.app.trace

import io.github.pdroacordi.llmgateway.gateway.infra.otel.RecordingTracing
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary

/** Import it: every span of the context is then in `RecordingTracing.spans`. Not a stereotype, so no scan finds it. */
class RecordingTracingWiring {
    @Bean
    @Primary
    fun recordingTracing(): RecordingTracing = RecordingTracing()
}
