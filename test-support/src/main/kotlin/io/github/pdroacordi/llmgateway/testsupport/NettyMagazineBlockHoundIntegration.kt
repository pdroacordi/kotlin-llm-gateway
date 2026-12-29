package io.github.pdroacordi.llmgateway.testsupport

import reactor.blockhound.BlockHound
import reactor.blockhound.integration.BlockHoundIntegration

/**
 * Netty's default allocator takes a lock to add a magazine when threads contend for one, a few times in a process and
 * never across I/O (docs/knowledge/gotchas/netty-adaptive-allocator-parks-while-it-expands-its-magazines.md).
 */
class NettyMagazineBlockHoundIntegration : BlockHoundIntegration {
    override fun applyTo(builder: BlockHound.Builder) {
        builder.allowBlockingCallsInside(MAGAZINES, "tryExpandMagazines")
    }

    private companion object {
        const val MAGAZINES = "io.netty.buffer.AdaptivePoolingAllocator\$MagazineGroup"
    }
}
