package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.QuicError
import com.ditchoom.quic.quiche.core.demux.withCoreEchoServer
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.core.udp.Granted
import com.ditchoom.testkit.flight.recordedBlocking
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertIs

private val realClock = RealClock(RealTime.LoopbackSocket)

/** On Apple a core client's datagrams ride Network.framework, not a socket of the loop's stack. */
class AppleCoreClientRideTests {
    private val loops = LoopSet(1, clock = realClock, stack = testNetStack)

    @AfterTest
    fun closeLoops() = loops.close()

    @Test
    fun aClientOnApplePathFollowsAndEchoes() =
        recordedBlocking {
            assertIs<ClientRide.PathFollowing>(clientRideOfThisPlatform)
            withCoreEchoServer(realClock) { server ->
                val client = connectCore(realClock, server.port, loops = loops)
                try {
                    // Only a Network.framework connection leaves its buffer sizes unreported.
                    assertIs<Granted.NotReported>(client.socket.granted, "the client's datagrams rode Network.framework")
                    val payload = Random(3).nextBytes(64 * 1024)
                    assertContentEquals(payload, echoOver(client.connection.openStream(), payload))
                } finally {
                    client.connection.close(QuicError.NoError)
                }
            }
        }
}
