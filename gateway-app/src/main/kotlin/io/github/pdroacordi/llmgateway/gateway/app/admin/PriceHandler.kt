package io.github.pdroacordi.llmgateway.gateway.app.admin

import io.github.pdroacordi.llmgateway.gateway.app.web.readJsonObject
import io.github.pdroacordi.llmgateway.gateway.core.cost.PriceAdminService
import io.github.pdroacordi.llmgateway.gateway.providers.json.exactTreeReader
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.web.reactive.function.server.ServerRequest
import org.springframework.web.reactive.function.server.ServerResponse
import tools.jackson.databind.json.JsonMapper

/** The price routes of `/admin/v1`. The audit line holds the ID only. */
class PriceHandler(
    private val service: PriceAdminService,
    mapper: JsonMapper,
) {
    private val trees = mapper.exactTreeReader()
    private val prices = PriceResponseWriter(mapper)
    private val writer = AdminResponseWriter(mapper)

    suspend fun add(request: ServerRequest): ServerResponse {
        val added = service.add(PriceRequestReader.newPrice(request.readJsonObject(trees))).orThrow()
        log.info("Price added: price={}", added.price.id)
        return writer.created(prices.price(added))
    }

    suspend fun list(request: ServerRequest): ServerResponse {
        val page = service.list(AdminRequestReader.page(request)).orThrow()
        return writer.ok(writer.list(page, { it.price.id.toString() }, prices::price))
    }

    private companion object {
        val log: Logger = LoggerFactory.getLogger(PriceHandler::class.java)
    }
}
