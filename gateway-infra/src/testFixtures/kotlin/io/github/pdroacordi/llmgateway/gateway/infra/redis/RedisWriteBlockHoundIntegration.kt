package io.github.pdroacordi.llmgateway.gateway.infra.redis

import reactor.blockhound.BlockHound
import reactor.blockhound.integration.BlockHoundIntegration

/**
 * A command's write takes two locks of Lettuce, and a thread that meets another at one parks. One guards the count of
 * writers and the other reads the size of a bounded queue; neither is held across I/O, so only these calls are allowed
 * (RL-01 claim U3). An error thrown in the first would also leave its count wrong, and every later writer would spin.
 */
class RedisWriteBlockHoundIntegration : BlockHoundIntegration {
    override fun applyTo(builder: BlockHound.Builder) {
        builder
            .allowBlockingCallsInside("io.lettuce.core.protocol.SharedLock", "incrementWriters")
            .allowBlockingCallsInside("io.lettuce.core.protocol.DefaultEndpoint", "validateWrite")
    }
}
