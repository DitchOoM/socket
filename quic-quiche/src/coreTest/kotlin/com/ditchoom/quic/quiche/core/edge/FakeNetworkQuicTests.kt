@file:OptIn(ExperimentalDatagramApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.Host
import com.ditchoom.address.IpAddress
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicListener
import com.ditchoom.quic.QuicServe
import com.ditchoom.quic.acceptEachStream
import com.ditchoom.quic.forServer
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.quiche.connectQuicOnCore
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.platformTlsConfig
import com.ditchoom.quic.quiche.serveQuicOnCore
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.testkit.fault.FaultSchedule
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.testkit.net.FakeNetwork
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.ToConvert)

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
            assertIs<QuicServe.Serving<QuicListener<QuicConnection>>>(
                serveQuicOnCore(
                    FakeDatagramChannel.over(net, serverPort),
                    platformTlsConfig(),
                    options.forServer(),
                    memory = leakedMemory(),
                ),
            )
        val listener = served.value
        val handlers = backgroundScope.launch { listener.serve { acceptEachStream(::sharedPortEcho) } }
        val at = SocketAddress(IpAddress(net.addressOf("chat.test")), Port(SERVER_PORT))
        val connection =
            connectQuicOnCore(
                FakeDatagramChannel.over(net, clientPort),
                at,
                Host("localhost"),
                options,
                30.seconds,
                realClock.clocks,
                memory = leakedMemory(),
            ).getOrElse { throw AssertionError("not connected across the fake network: $it") }
        assertSharedPortEchoes(connection, 0)
        connection.abort(QuicAppErrorCode(0))
        handlers.cancel()
        listener.closeAll()
    }

    private companion object {
        const val SERVER_PORT = 4433
        val options =
            QuicClientOptions.Default
                .withApplicationProtocols(listOf(ApplicationProtocol("test")))
                .withCertificateCheck(QuicCertificateCheck.Skipped)
                .withIdleTimeout((IdleTimeout.After.of(10.seconds) as IdleTimeout.After.Made.Ok).timeout)
    }
}
