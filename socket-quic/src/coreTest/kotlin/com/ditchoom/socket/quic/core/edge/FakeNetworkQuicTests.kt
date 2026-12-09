@file:OptIn(ExperimentalDatagramApi::class)

package com.ditchoom.socket.quic.core.edge

import com.ditchoom.socket.ApplicationProtocol
import com.ditchoom.socket.IpFamily
import com.ditchoom.socket.ResolvedAddress
import com.ditchoom.socket.quic.IdleTimeout
import com.ditchoom.socket.quic.PeerVerification
import com.ditchoom.socket.quic.QuicCloseChoice
import com.ditchoom.socket.quic.QuicEndpoint
import com.ditchoom.socket.quic.QuicListener
import com.ditchoom.socket.quic.QuicOptions
import com.ditchoom.socket.quic.QuicServe
import com.ditchoom.socket.quic.connectQuicOnCore
import com.ditchoom.socket.quic.core.testing.platformTlsConfig
import com.ditchoom.socket.quic.getOrElse
import com.ditchoom.socket.quic.serveQuicOnCore
import com.ditchoom.socket.testkit.fault.FaultSchedule
import com.ditchoom.socket.testkit.flight.recordedTest
import com.ditchoom.socket.testkit.net.FakeNetwork
import com.ditchoom.socket.udp.ExperimentalDatagramApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Real quiche, client and server in one test, no real sockets: their datagrams cross a [FakeNetwork]'s path on the test's
 * virtual clock, so the path's delay costs no wall time. quiche's own timers (loss recovery, PTO) read the machine's clock,
 * which a published library cannot pin, so a lost datagram is recovered after quiche's real timeout; the assertions are
 * outcomes, never which datagram was lost.
 */
class FakeNetworkQuicTests {
    @Test
    fun aQuicClientAndServerEchoAcrossAPathWhoseDelayIsVirtual() =
        recordedTest(timeout = 60.seconds) {
            val net = FakeNetwork(this)
            net.path(oneWay = 40.milliseconds)
            echoAcross(net)
            assertTrue(
                testScheduler.currentTime >= 4 * 40,
                "a handshake and an echo cross the 40 ms path at least four times: ${testScheduler.currentTime} ms",
            )
        }

    @Test
    fun aQuicStreamSurvivesLossOnThePathAndTheNetworkSaysItLostSome() =
        recordedTest(timeout = 60.seconds) {
            val net = FakeNetwork(this)
            net.path(oneWay = 20.milliseconds, faults = FaultSchedule { dropEvery(n = 4, offset = 2) })
            echoAcross(net)
            assertTrue(net.datagramsLost > 0, "the schedule dropped none of ${net.datagramsSent} datagrams")
        }

    /**
     * The QUIC calls run on [Dispatchers.Default]: their own deadlines and setup waits are real time on real threads, and on
     * the test's dispatcher `runTest` would skip them in virtual time. Only the path, the network's, is virtual.
     */
    private suspend fun kotlinx.coroutines.test.TestScope.echoAcross(net: FakeNetwork) =
        withContext(Dispatchers.Default) { quicEchoAcross(net) }

    private suspend fun kotlinx.coroutines.test.TestScope.quicEchoAcross(net: FakeNetwork) {
        val serverPort = net.udp("chat.test", SERVER_PORT)
        val clientPort = net.udp("client.test")
        val served =
            assertIs<QuicServe.Serving<QuicListener>>(
                serveQuicOnCore(FakeDatagramChannel.over(net, serverPort), platformTlsConfig(), options),
            )
        val listener = served.value
        val handlers = backgroundScope.launch { listener.serve { handleStreams(::sharedPortEcho) } }
        val at = QuicEndpoint(ResolvedAddress(net.addressOf("chat.test"), IpFamily.V4), SERVER_PORT)
        val connection =
            connectQuicOnCore(FakeDatagramChannel.over(net, clientPort), at, "localhost", options, 30.seconds)
                .getOrElse { throw AssertionError("not connected across the fake network: $it") }
        assertSharedPortEchoes(connection, 0)
        connection.close(QuicCloseChoice.Immediate())
        handlers.cancel()
        listener.close()
    }

    private companion object {
        const val SERVER_PORT = 4433
        val options =
            QuicOptions(
                applicationProtocols = listOf(ApplicationProtocol("test")),
                peerVerification = PeerVerification.Skipped,
                idleTimeout = IdleTimeout.After(10.seconds),
            )
    }
}
