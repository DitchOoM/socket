@file:OptIn(ExperimentalDatagramApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.Host
import com.ditchoom.address.IpAddress
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.io.Deadline
import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.QuicAccept
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicConnect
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
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.testkit.net.FakeNetwork
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.ToConvert)

/**
 * A listener that stopped accepting takes no new client but keeps its port and the connections it has: real quiche on both
 * ends, the datagrams crossing a fake network. The outcomes are the assertions, never a time: a new client's connect does not
 * succeed, and the connection that was there before goes on echoing over the same port.
 */
class ListenerStopsAcceptingTests {
    @Test
    fun aListenerThatStoppedAcceptingRefusesANewClientAndKeepsItsPortAndItsConnection() =
        recordedTest(timeout = 60.seconds) {
            val net = FakeNetwork(this)
            net.path(oneWay = 5.milliseconds)
            withContext(Dispatchers.Default) {
                val serverPort = net.udp("chat.test", SERVER_PORT)
                val first = net.udp("first.test")
                val second = net.udp("second.test")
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
                val handlers = launch { listener.serve { acceptEachStream(::sharedPortEcho) } }
                val at = SocketAddress(IpAddress(net.addressOf("chat.test")), Port(SERVER_PORT))
                val before =
                    connectQuicOnCore(
                        FakeDatagramChannel.over(net, first),
                        at,
                        Host("localhost"),
                        options,
                        30.seconds,
                        realClock.clocks,
                        memory = leakedMemory(),
                    ).getOrElse { throw AssertionError("not connected before the listener stopped: $it") }
                assertSharedPortEchoes(before, 0)

                listener.stopAccepting()

                val after =
                    connectQuicOnCore(
                        FakeDatagramChannel.over(net, second),
                        at,
                        Host("localhost"),
                        options,
                        2.seconds,
                        realClock.clocks,
                        memory = leakedMemory(),
                    )
                assertIs<QuicConnect.Failed>(after, "a new client's Initial is dropped, so nothing connects: $after")
                assertSharedPortEchoes(before, 1)
                before.abort(QuicAppErrorCode(0))
                handlers.cancel()
                listener.closeAll()
            }
        }

    @Test
    fun aListenerThatStoppedAcceptingAnswersWhatWasOfferedThenClosed() =
        recordedTest(timeout = 60.seconds) {
            val net = FakeNetwork(this)
            net.path(oneWay = 5.milliseconds)
            withContext(Dispatchers.Default) {
                val serverPort = net.udp("chat.test", SERVER_PORT)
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
                listener.stopAccepting()
                assertSame(QuicAccept.StoppedAccepting, listener.accept(Deadline.UntilClosed))
                listener.closeAll()
            }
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
