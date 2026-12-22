@file:OptIn(InternalSocketApi::class)

package com.ditchoom.quic.quiche

import com.ditchoom.address.Dial
import com.ditchoom.outcome.Failure
import com.ditchoom.quic.Alpn
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.connectQuic
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.Unreachable
import com.ditchoom.transport.connectionScope
import kotlinx.coroutines.runBlocking
import java.net.DatagramSocket
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.time.Duration.Companion.seconds

/**
 * A connect to a UDP port nobody listens on answers a typed [Unreachable], never a catch-all: the network said port unreachable
 * (an ICMP error the kernel hands back as a refusal), or the handshake ran out of time. A reason that only says "this side
 * closed the handshake with InternalError" is a defect of the answer, not an answer.
 */
class ConnectToClosedPortTests {
    private fun closedUdpPort(): Int = DatagramSocket(0, java.net.InetAddress.getByName("127.0.0.1")).use { it.localPort }

    @Test
    fun aClosedPortAnswersARefusalOrAHandshakeTimeoutNotAnUnclassifiedClose() =
        runBlocking {
            val port = closedUdpPort()
            val answer =
                connectionScope(TransportConfig.Default.withConnectTimeout(3.seconds)) {
                    connectQuic(Quiche, Dial("127.0.0.1", port), Alpn("h3"), QuicOptions.Default)
                }
            var failure: Failure? = null
            answer.fold({ it.abort() }, { failure = it })
            val why = assertIs<Unreachable>(assertNotNull(failure, "the connect must fail: nothing listens on port $port")).why
            assert(why is TransportFailure.Connect.Refused || why is TransportFailure.Timeout) {
                "a closed UDP port answered $why; want Connect.Refused (ICMP port unreachable) or a handshake Timeout"
            }
        }
}
