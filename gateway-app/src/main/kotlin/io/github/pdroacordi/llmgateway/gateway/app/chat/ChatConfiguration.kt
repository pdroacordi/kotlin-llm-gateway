package io.github.pdroacordi.llmgateway.gateway.app.chat

import io.github.pdroacordi.llmgateway.gateway.core.cache.ResponseCache
import io.github.pdroacordi.llmgateway.gateway.core.chat.ChatCompletionService
import io.github.pdroacordi.llmgateway.gateway.core.chat.ChatModelPort
import io.github.pdroacordi.llmgateway.gateway.core.chat.ModelResolver
import io.github.pdroacordi.llmgateway.gateway.core.chat.UsageEstimator
import io.github.pdroacordi.llmgateway.gateway.core.cost.CallMeter
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.web.reactive.function.server.RouterFunction
import org.springframework.web.reactive.function.server.ServerResponse
import tools.jackson.databind.json.JsonMapper
import java.time.Clock
import kotlin.time.TimeSource

@Configuration(proxyBeanMethods = false)
class ChatConfiguration {
    @Bean
    fun usageEstimator(): UsageEstimator = UsageEstimator()

    @Bean
    fun chatCompletionService(
        resolver: ModelResolver,
        port: ChatModelPort,
        estimator: UsageEstimator,
        meter: CallMeter,
        cache: ResponseCache,
    ): ChatCompletionService = ChatCompletionService(resolver, port, estimator, TimeSource.Monotonic, meter, cache)

    @Bean
    fun chatHandler(
        service: ChatCompletionService,
        mapper: JsonMapper,
        clock: Clock,
    ): ChatHandler = ChatHandler(service, mapper, clock)

    @Bean
    fun chatRoutes(handler: ChatHandler): RouterFunction<ServerResponse> = ChatRoutes.routes(handler)
}
