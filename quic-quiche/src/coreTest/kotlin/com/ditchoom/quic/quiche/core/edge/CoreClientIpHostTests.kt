package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.Host
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.testkit.flight.recordedBlocking
import kotlinx.coroutines.awaitCancellation
import kotlin.test.Test
import kotlin.test.assertIs

private val realClock = RealClock(RealTime.LoopbackSocket)

/**
 * A client given an IP address as the server connects like one given a name, with verification off: the address is no
 * server name on the wire (see the JVM `CoreClientSniTests`), and its absence is no reason to fail the handshake.
 */
class CoreClientIpHostTests {
    @Test
    fun aClientGivenAnIpv4AddressConnectsWithVerificationOff() =
        recordedBlocking {
            withCoreServer(realClock, onConnection = { awaitCancellation() }) { server ->
                val client = connectCore(realClock, server.port, host = "127.0.0.1", identity = Host("127.0.0.1"), loops = realClock.loops)
                assertIs<EdgeEnd.Open>(client.connection.end(), "an address as the server connects")
                client.connection.close(QuicError.NoError)
            }
        }
}
