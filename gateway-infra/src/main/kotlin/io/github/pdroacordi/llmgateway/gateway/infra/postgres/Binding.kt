package io.github.pdroacordi.llmgateway.gateway.infra.postgres

import io.github.pdroacordi.llmgateway.gateway.core.team.Page
import io.github.pdroacordi.llmgateway.gateway.core.team.PageRequest
import org.springframework.r2dbc.core.DatabaseClient
import kotlin.uuid.Uuid
import kotlin.uuid.toJavaUuid

internal fun DatabaseClient.GenericExecuteSpec.bindPage(page: PageRequest): DatabaseClient.GenericExecuteSpec =
    bind("after", (page.after ?: Uuid.NIL).toJavaUuid()).bind("limit", page.limit + 1)

// The extra row sets hasMore.
internal fun <T> List<T>.toPage(page: PageRequest): Page<T> = Page(take(page.limit), size > page.limit)

internal inline fun <reified T : Any> DatabaseClient.GenericExecuteSpec.bindOrNull(
    name: String,
    value: T?,
): DatabaseClient.GenericExecuteSpec = if (value == null) bindNull(name, T::class.javaObjectType) else bind(name, value)
