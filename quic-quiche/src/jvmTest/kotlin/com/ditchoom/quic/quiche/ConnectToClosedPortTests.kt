@file:OptIn(InternalSocketApi::class)

package com.ditchoom.quic.quiche

import com.ditchoom.address.Dial
import com.ditchoom.outcome.Failure
import com.ditchoom.quic.Alpn
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.connectQuic
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testshared.onAPortNoSystemHandsOut
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.Unreachable
import com.ditchoom.transport.connectionScope
import java.net.DatagramSocket
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * A connect to a UDP port nobody listens on answers a typed [Unreachable], never a catch-all: the network said port unreachable
 * (an ICMP error the kernel hands back as a refusal), or the handshake ran out of time. A reason that only says "this side
 * closed the handshake with InternalError" is a defect of the answer, not an answer.
 */
class ConnectToClosedPortTests {
    /** A port nobody holds, among those no system hands out: the system's own pick, given up, is the next outgoing connection's. */
    private fun portNobodyHolds(): Int =
        onAPortNoSystemHandsOut { port ->
            try {
                DatagramSocket(port, java.net.InetAddress.getByName("127.0.0.1")).use { port }
            } catch (e: java.net.BindException) {
                null
            }
        }

    @Test
    fun aClosedPortAnswersARefusalOrAHandshakeTimeoutNotAnUnclassifiedClose() =
        recordedBlocking {
            val port = portNobodyHolds()
            val failure: Failure? =
                connectionScope(TransportConfig.Default.withConnectTimeout(3.seconds)) {
                    connectQuic(Quiche, Dial("127.0.0.1", port), Alpn("h3"), QuicClientOptions.Default).fold({ null }, { it })
                }
            val why = assertIs<Unreachable>(assertNotNull(failure, "the connect must fail: nothing listens on port $port")).why
            assertTrue(
                why is TransportFailure.Connect.Refused || why is TransportFailure.Timeout,
                "a closed UDP port answered $why; want Connect.Refused (ICMP port unreachable) or a handshake Timeout",
            )
        }
}
