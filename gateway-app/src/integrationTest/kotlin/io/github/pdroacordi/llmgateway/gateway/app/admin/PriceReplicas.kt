package io.github.pdroacordi.llmgateway.gateway.app.admin

import io.github.pdroacordi.llmgateway.testsupport.PostgresDatabase

/** The arguments of one more gateway on [database]. It calls no provider, so `application.properties`' port stays. */
internal fun replicaArguments(
    database: PostgresDatabase,
    vararg more: String,
): Array<String> =
    arrayOf(
        "--server.port=0",
        "--llmgw.test.team-store=postgres",
        "--llmgw.test.price-store=postgres",
        "--llmgw.test.usage-ledger=postgres",
        "--spring.flyway.enabled=true",
        "--spring.flyway.url=${database.jdbcUrl}",
        "--spring.flyway.user=${database.username}",
        "--spring.flyway.password=${database.password}",
        "--spring.r2dbc.url=${database.r2dbcUrl}",
        "--spring.r2dbc.username=${database.username}",
        "--spring.r2dbc.password=${database.password}",
        *more,
    )

/** Invented rates: 3 USD per million tokens in and 15 out. */
internal fun priceBody(model: String): String =
    """{"provider":"openai","model":"$model","usd_per_million_tokens":{"input":"3","output":"15"}}"""
