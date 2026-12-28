package io.github.pdroacordi.llmgateway.gateway.app.admin

import org.springframework.http.HttpMethod
import org.springframework.web.reactive.function.server.RouterFunction
import org.springframework.web.reactive.function.server.ServerResponse
import org.springframework.web.reactive.function.server.coRouter

/** No route changes or removes a price (ADR-COST-01-006), so any other method is 405. */
object PriceRoutes {
    private const val PRICES = "/admin/v1/prices"

    fun routes(handler: PriceHandler): RouterFunction<ServerResponse> =
        coRouter {
            POST(PRICES, handler::add)
            GET(PRICES, handler::list)
            path(PRICES) { request -> AdminRoutes.notAllowed(request, HttpMethod.GET, HttpMethod.POST) }
        }
}
