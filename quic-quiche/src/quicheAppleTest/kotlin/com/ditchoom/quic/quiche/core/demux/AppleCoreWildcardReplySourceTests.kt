package com.ditchoom.quic.quiche.core.demux

import com.ditchoom.quic.QuicError
import com.ditchoom.quic.quiche.appleHostInterfaceAddresses
import com.ditchoom.quic.quiche.core.edge.connectCore
import com.ditchoom.quic.quiche.core.edge.echoOver
import com.ditchoom.quic.quiche.core.edge.openStream
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testkit.skip.SkipGate
import com.ditchoom.testkit.skip.SkipReason
import com.ditchoom.testkit.skip.recordSkip
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

private val realClock = RealClock(RealTime.LoopbackSocket)

/**
 * On Darwin a server bound to the wildcard answers each client from the address the client sent to (the RFC 3542
 * packet-info reply source), so a client that dials the host's interface address, not loopback, completes and echoes:
 * had the reply left from the address the kernel picks, the client's connected socket would drop it.
 */
class AppleCoreWildcardReplySourceTests {
    private val loops = LoopSet(1, clock = realClock, stack = testNetStack)

    @AfterTest
    fun closeLoops() = loops.close()

    @Test
    fun aClientDialingTheHostsInterfaceAddressOfAWildcardServerCompletesAndEchoes() =
        recordedBlocking {
            val dialed = appleHostInterfaceAddresses().firstOrNull { '.' in it }
            if (dialed == null) {
                recordSkip(
                    AppleCoreWildcardReplySourceTests::class,
                    SkipReason.HostBehaviourDiffers("the host has no IPv4 route, so it has no interface address to dial"),
                    SkipGate.HostCannotProvideIt("an IPv4 interface address"),
                )
                return@recordedBlocking
            }
            withCoreEchoServer(realClock, bind = wildcardV4()) { server ->
                val client = connectCore(realClock, server.port, host = dialed, loops = loops)
                try {
                    val payload = Random(1).nextBytes(1_024)
                    assertContentEquals(payload, echoOver(client.connection.openStream(), payload))
                } finally {
                    client.connection.close(QuicError.NoError)
                }
                assertEquals(1L, server.counts.accepted)
            }
        }
}
