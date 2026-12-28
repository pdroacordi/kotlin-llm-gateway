package io.github.pdroacordi.llmgateway.gateway.app.config

import io.github.pdroacordi.llmgateway.gateway.core.cost.CostCalculator
import io.github.pdroacordi.llmgateway.gateway.core.cost.PriceAdminService
import io.github.pdroacordi.llmgateway.gateway.core.cost.PriceBook
import io.github.pdroacordi.llmgateway.gateway.core.cost.PriceStorePort
import io.github.pdroacordi.llmgateway.gateway.core.request.UuidV7Generator
import io.github.pdroacordi.llmgateway.gateway.infra.postgres.PostgresPriceStore
import io.r2dbc.spi.ConnectionFactory
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.time.Clock
import kotlin.random.Random
import kotlin.time.toKotlinDuration

/** The only place that names the price store's adapter (ARCH-12). */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(PriceProperties::class)
class PriceConfiguration {
    @Bean
    fun priceStorePort(
        connections: ConnectionFactory,
        properties: PriceProperties,
    ): PriceStorePort {
        properties.validate()
        return PostgresPriceStore(connections, properties.storeTimeout.toKotlinDuration())
    }

    @Bean
    fun priceBook(store: PriceStorePort): PriceBook = PriceBook(store)

    @Bean
    fun costCalculator(book: PriceBook): CostCalculator = CostCalculator { book.catalog }

    @Bean
    fun priceAdminService(
        store: PriceStorePort,
        book: PriceBook,
        clock: Clock,
    ): PriceAdminService {
        // A price ID is not a secret, so it needs no DRBG.
        return PriceAdminService(store, book, UuidV7Generator(clock, Random.Default), clock)
    }

    // Spring destroys it before the pool it reads through, so a shutdown logs no failed refresh.
    @Bean
    fun priceCatalogRefresher(
        book: PriceBook,
        properties: PriceProperties,
    ): PriceCatalogRefresher =
        PriceCatalogRefresher(
            book,
            properties.refreshInterval.toKotlinDuration(),
            properties.startupTimeout.toKotlinDuration(),
        )
}
