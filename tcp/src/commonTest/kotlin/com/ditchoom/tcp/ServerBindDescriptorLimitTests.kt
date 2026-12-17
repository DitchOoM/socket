@file:OptIn(ExperimentalSansIoApi::class, InternalIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.io.DescriptorLimit
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.readDescriptorLimit
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.orReturn
import com.ditchoom.sansio.AllLayers
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Observed
import com.ditchoom.sansio.Observer
import com.ditchoom.transport.DescriptorLimitLow
import com.ditchoom.transport.DescriptorLimitPolicy
import com.ditchoom.transport.LOW_DESCRIPTOR_LIMIT
import com.ditchoom.transport.ServerSocket
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.milliseconds

/**
 * A server bound through the public API tells its observer a [DescriptorLimitLow] exactly when the process's soft limit,
 * read after the bind (and after the raise, where the platform raises), is below [LOW_DESCRIPTOR_LIMIT]: on a runner with
 * a high limit nothing is told, on one with a low limit it is, on the JVM as on Native. Where the limit is unreadable
 * (Node, a browser) nothing is told.
 */
class ServerBindDescriptorLimitTests {
    @Test
    fun aBindTellsTheLowLimitIfAndOnlyIfTheLimitIsLowAfterTheBind() =
        runTestNoTimeSkipping {
            if (!networkCapabilities().transports.contains(TransportKind.TCP)) return@runTestNoTimeSkipping
            for (policy in listOf(DescriptorLimitPolicy.RaiseToHard, DescriptorLimitPolicy.LeaveAsIs)) {
                val told = Channel<Observed>(Channel.UNLIMITED)
                val config =
                    TransportConfig.Default
                        .leaked()
                        .withDescriptorLimit(
                            policy,
                        ).observe(AllLayers.Info, Observer { told.trySend(it) })
                val server = ServerSocket.bindLoopback(0, config).orReturn { error("not bound: $it") }
                try {
                    // The observer is told off the caller's thread, in order: wait for a quiet lane.
                    delay(QUIET.milliseconds)
                    val soft = readDescriptorLimit()
                    val expected = soft is DescriptorLimit.Soft && soft.descriptors < LOW_DESCRIPTOR_LIMIT
                    val lows = mutableListOf<DescriptorLimitLow>()
                    while (true) (told.tryReceive().getOrNull() ?: break).let { if (it is DescriptorLimitLow) lows += it }
                    assertEquals(expected, lows.isNotEmpty(), "policy $policy, limit $soft, told $lows")
                    lows.forEach { assertIs<DescriptorLimit.Soft>(it.limits.soft) }
                } finally {
                    server.close()
                }
            }
        }

    private companion object {
        const val QUIET = 300
    }
}
