package io.github.pdroacordi.llmgateway.gateway.core.cost

import io.github.pdroacordi.llmgateway.gateway.core.chat.Deployment
import io.github.pdroacordi.llmgateway.gateway.core.chat.DeploymentId
import io.github.pdroacordi.llmgateway.gateway.core.chat.ModelName
import io.github.pdroacordi.llmgateway.gateway.core.request.RequestId
import io.github.pdroacordi.llmgateway.gateway.core.team.TestKeys
import java.time.Instant
import kotlin.uuid.Uuid

/** Metered calls of [TestPrices.KEY]'s model. */
object TestCalls {
    /** To the millisecond, as a request ID keeps it. */
    val RECEIVED_AT: Instant = Instant.parse("2026-12-28T12:00:01.500Z")

    /** The IDs of one instant sort as their numbers do. */
    fun requestId(
        number: Long = 1,
        at: Instant = RECEIVED_AT,
    ): RequestId =
        RequestId(
            Uuid.fromLongs(
                (at.toEpochMilli() shl TIMESTAMP_SHIFT) or VERSION_7,
                Long.MIN_VALUE or number,
            ),
        )

    fun call(
        number: Long = 1,
        index: Int = 0,
        model: String = TestPrices.KEY.model.value,
        operation: CallOperation = CallOperation.CHAT,
    ): MeteredCall =
        MeteredCall(
            UsageEventId(requestId(number), CallIndex(index)),
            TestKeys.TEAM_ID,
            operation,
            Deployment(DeploymentId("anthropic"), TestPrices.KEY.provider, ModelName(model)),
        )

    private const val TIMESTAMP_SHIFT = 16
    private const val VERSION_7 = 0x7000L
}
