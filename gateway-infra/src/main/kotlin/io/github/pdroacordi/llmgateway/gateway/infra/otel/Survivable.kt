package io.github.pdroacordi.llmgateway.gateway.infra.otel

import java.util.ServiceConfigurationError

/**
 * Whether tracing may absorb this and carry on without the span. The errors named are those of a dependency that does
 * not link. Any other `Error` propagates: the JVM's own, and BlockHound's, which a test must see.
 */
internal val Throwable.isSurvivable: Boolean
    get() = this is Exception || this is LinkageError || this is ServiceConfigurationError || this is AssertionError
