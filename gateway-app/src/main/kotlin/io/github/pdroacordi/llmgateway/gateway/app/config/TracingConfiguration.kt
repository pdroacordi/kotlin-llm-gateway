package io.github.pdroacordi.llmgateway.gateway.app.config

import io.github.pdroacordi.llmgateway.gateway.app.trace.ServerSpanDecorator
import io.github.pdroacordi.llmgateway.gateway.core.trace.RequestTracer
import io.github.pdroacordi.llmgateway.gateway.infra.otel.OtelTracing
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(TracingProperties::class)
class TracingConfiguration {
    // Warmed before the server accepts requests. Spring closes it, which flushes the last spans.
    @Bean
    fun requestTracer(
        properties: TracingProperties,
        @Value("\${spring.application.name}") serviceName: String,
    ): RequestTracer = OtelTracing(properties.toConfig(serviceName)).also(OtelTracing::warmUp)

    @Bean
    fun serverSpanDecorator(tracer: RequestTracer): ServerSpanDecorator = ServerSpanDecorator(tracer)
}
