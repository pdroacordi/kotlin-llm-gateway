package io.github.pdroacordi.llmgateway.gateway.app.trace

import io.github.pdroacordi.llmgateway.gateway.core.trace.RequestTracer
import org.springframework.http.server.reactive.HttpHandler
import org.springframework.http.server.reactive.HttpHandlerDecoratorFactory
import org.springframework.web.util.pattern.PathPattern
import org.springframework.web.util.pattern.PathPatternParser
import reactor.core.publisher.Mono
import reactor.core.publisher.SignalType

/**
 * Opens the server span outside every filter and the error mapper, so it sees the status they settle on, and ends it on
 * the response's last signal (ADR-OBS-01-003). `RequestContextWebFilter` takes the span from the Reactor context.
 */
class ServerSpanDecorator(
    private val tracer: RequestTracer,
) : HttpHandlerDecoratorFactory {
    override fun apply(delegate: HttpHandler): HttpHandler =
        HttpHandler { request, response ->
            if (UNTRACED.matches(request.path.pathWithinApplication())) {
                delegate.handle(request, response)
            } else {
                Mono.defer {
                    // Sent twice, it is malformed.
                    val traceparent = request.headers[TRACEPARENT]?.singleOrNull()
                    val span = ServerSpan(tracer.begin(request.method.name(), request.uri.scheme, traceparent))
                    Mono
                        .defer { delegate.handle(request, response) }
                        .doFinally { signal -> span.end(response, disconnected = signal == SignalType.CANCEL) }
                        .contextWrite { it.put(ServerSpan::class.java, span) }
                }
            }
        }

    private companion object {
        const val TRACEPARENT = "traceparent"

        // Health probes would be most of the traces.
        val UNTRACED: PathPattern = PathPatternParser.defaultInstance.parse("/actuator/**")
    }
}
