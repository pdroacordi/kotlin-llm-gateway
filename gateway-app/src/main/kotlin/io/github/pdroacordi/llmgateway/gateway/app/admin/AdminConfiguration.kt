package io.github.pdroacordi.llmgateway.gateway.app.admin

import io.github.pdroacordi.llmgateway.gateway.core.cache.ResponseCachePort
import io.github.pdroacordi.llmgateway.gateway.core.cost.PriceAdminService
import io.github.pdroacordi.llmgateway.gateway.core.team.TeamAdminService
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.web.reactive.function.server.RouterFunction
import org.springframework.web.reactive.function.server.ServerResponse
import tools.jackson.databind.json.JsonMapper

@Configuration(proxyBeanMethods = false)
class AdminConfiguration {
    @Bean
    fun adminHandler(
        service: TeamAdminService,
        cache: ResponseCachePort,
        mapper: JsonMapper,
    ): AdminHandler = AdminHandler(service, cache, mapper)

    @Bean
    fun priceHandler(
        service: PriceAdminService,
        mapper: JsonMapper,
    ): PriceHandler = PriceHandler(service, mapper)

    @Bean
    fun priceRoutes(handler: PriceHandler): RouterFunction<ServerResponse> = PriceRoutes.routes(handler)

    @Bean
    fun adminRoutes(handler: AdminHandler): RouterFunction<ServerResponse> = AdminRoutes.routes(handler)
}
