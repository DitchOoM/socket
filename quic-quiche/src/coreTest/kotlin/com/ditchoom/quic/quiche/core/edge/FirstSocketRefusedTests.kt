@file:OptIn(InternalDatagramLoopApi::class, InternalIoApi::class, InternalSocketApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.Dial
import com.ditchoom.address.Dialed
import com.ditchoom.address.IpAddress
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.BatchCall
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.PlatformDomain
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicConnect
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicServe
import com.ditchoom.quic.QuicSocketFault
import com.ditchoom.quic.quicBufferFactory
import com.ditchoom.quic.quiche.CoreLoopThreadRefused
import com.ditchoom.quic.quiche.SocketMemoryFailed
import com.ditchoom.quic.quiche.SocketNotOpened
import com.ditchoom.quic.quiche.answered
import com.ditchoom.quic.quiche.asThisDeviceSays
import com.ditchoom.quic.quiche.candidatesDial
import com.ditchoom.quic.quiche.core.loop.LoopIo
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.loop.platformLinks
import com.ditchoom.quic.quiche.core.observe.LoopEnd
import com.ditchoom.quic.quiche.core.ready.NetStack
import com.ditchoom.quic.quiche.core.testing.HandClock
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.core.udp.SocketBuffers
import com.ditchoom.quic.quiche.core.udp.SocketPeer
import com.ditchoom.quic.quiche.link.NativeLinks
import com.ditchoom.quic.quiche.servedOrWhyNot
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.quic.tuning.UdpBatching
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.DeviceNetwork
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NetworkRefusal
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.tls.ApplicationProtocol
import com.ditchoom.udp.DatagramEngine
import com.ditchoom.udp.InternalDatagramLoopApi
import com.ditchoom.udp.LinkSpec
import com.ditchoom.udp.Opened
import com.ditchoom.udp.Opening
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.LoopbackSocket)

/**
 * A phone without a network dials all the time. Whatever the platform's engine says to a connect's or a serve's first socket, the call answers
 * it as a value; nothing of it is thrown at an application, which could not name the class.
 */
open class FirstSocketRefusedTests {
    /** The stack the sockets are opened on: this process's. A JVM holds the JDK's too, as Windows runs on it. */
    internal open val stack: NetStack get() = testNetStack

    /** An engine that refuses every socket with [refusal]. */
    private class Refuses(
        private val refusal: DatagramRefusal.OpenRefusal,
        real: DatagramEngine,
    ) : DatagramEngine by real {
        override fun open(spec: LinkSpec): Opened = Opened.Refused(refusal)

        override fun openWithoutWaiting(spec: LinkSpec): Opening = Opening.Settled(open(spec))
    }

    /** No network, or none that leads to the peer. */
    private val noWay: List<DatagramRefusal.OpenRefusal> =
        listOf(
            DatagramRefusal.LinkRefusal.NetworkGone,
            DatagramRefusal.Address.FamilyUnsupported,
            DatagramRefusal.Pin.NetworkGone,
        )

    private val others: List<DatagramRefusal.OpenRefusal> =
        listOf(
            DatagramRefusal.LinkRefusal.Broken.CallRefused(BatchCall.SendSeveral),
            DatagramRefusal.LinkRefusal.Broken.Unsupported,
            DatagramRefusal.LinkRefusal.Broken.Invalid,
            DatagramRefusal.LinkRefusal.Broken.OutOfMemory,
            DatagramRefusal.LinkRefusal.Broken.Aborted,
            DatagramRefusal.LinkRefusal.Broken.Io,
            DatagramRefusal.LinkRefusal.Broken.Os
                .of(57),
            DatagramRefusal.LinkRefusal.Broken.Unnamed,
            DatagramRefusal.LinkRefusal.Broken.Platform(PlatformDomain.NetworkFramework, 1),
            DatagramRefusal.Address.InUse,
            DatagramRefusal.Address.Unavailable,
            DatagramRefusal.Address.NotPermitted,
            DatagramRefusal.Address.DualStackOnly,
            DatagramRefusal.Group.NotPermitted,
            DatagramRefusal.Pin.Unpinnable,
            DatagramRefusal.Pin.NotPermitted,
            DatagramRefusal.Pin.Refused(DatagramRefusal.LinkRefusal.Broken.Unnamed),
            DatagramRefusal.NativeAccessClosed("--add-opens"),
            DatagramRefusal.IoUringUnavailable,
        )

    private val descriptors = listOf(DatagramRefusal.Descriptors.Process, DatagramRefusal.Descriptors.System)

    @Test
    fun aDialWithoutAWayToThePeerAnswersNoUsablePathWhateverTheEngineCallsIt() =
        recordedBlocking {
            for (refusal in noWay) assertEquals(QuicConnectionEnd.Network.Gone.NoPathLeft, dialled(refusal), "$refusal")
        }

    @Test
    fun aDialWhoseSocketIsRefusedForAnythingElseAnswersTheRefusal() =
        recordedBlocking {
            for (refusal in others) {
                val end = assertIs<QuicConnectionEnd.Network.SocketFailed>(dialled(refusal), "$refusal")
                assertIs<SocketNotOpened>(assertIs<QuicSocketFault.OpenRefused>(end.fault, "$refusal").thrown, "$refusal")
            }
            for (refusal in descriptors) {
                val end = assertIs<QuicConnectionEnd.Network.SocketFailed>(dialled(refusal), "$refusal")
                assertIs<QuicSocketFault.DescriptorsExhausted>(end.fault, "$refusal")
            }
        }

    @Test
    fun aServeWhoseSocketIsRefusedAnswersTheRefusal() =
        recordedBlocking {
            for (refusal in noWay + others + descriptors) {
                val served =
                    servedOrWhyNot<QuicConnection> {
                        openServerLink(refusing(refusal), ANY, SocketBuffers.Default, UdpBatching.Newest)
                        throw AssertionError("$refusal opened a socket")
                    }
                assertIs<QuicServe.Failed>(served, "$refusal")
            }
        }

    /** The whole dial of a name with an address of each family, while there is no network: both are tried, and the answer is a value. */
    @Test
    fun aRaceWithoutANetworkAnswersNoUsablePath() =
        recordedBlocking {
            val clock = HandClock()
            val loops =
                LoopSet(1, clock = realClock, stack = stack, links = { links(DatagramRefusal.LinkRefusal.NetworkGone) })
            try {
                val config = TransportConfig.Default
                val answer =
                    answered {
                        connectOnTheCore(
                            candidatesDial(
                                listOf(SocketAddress(IpAddress("::1"), PORT), SocketAddress(IpAddress("127.0.0.1"), PORT)),
                                "peer.example",
                            ),
                            options,
                            config,
                            ConnectDeadline.after(30.seconds, clock.clocks()),
                            config.quicBufferFactory(),
                            loops = loops,
                        )
                    }
                assertEquals(QuicConnectionEnd.Network.Gone.NoPathLeft, assertIs<QuicConnect.Failed>(answer, "$answer").end)
            } finally {
                loops.close()
            }
        }

    /** The device is asked once, only where the peer had no way, and not where no allowed network is here: another network of the device is not one this connect may use. */
    @Test
    fun aDialWithoutAWayAsksTheDeviceForItsNetwork() =
        recordedBlocking<Unit> {
            val noWay = QuicConnect.Failed(QuicConnectionEnd.Network.Gone.NoPathLeft)
            for (network in DeviceNetwork.entries) {
                val told = noWay.asThisDeviceSays { network }
                assertEquals(network, assertIs<QuicConnect.Failed>(told).network)
            }
            val reset = QuicConnect.Failed(QuicConnectionEnd.Network.Unexplained)
            assertEquals(DeviceNetwork.Unsaid, assertIs<QuicConnect.Failed>(reset.asThisDeviceSays { error("asked") }).network)
            val none = TransportFailure.Connect.NoAllowedNetwork(Dialed.Target(Dial("192.0.2.1", 443)), NetworkRefusal.NoneIsHere)
            val refused = answered { throw TransportException(none) }.asThisDeviceSays { error("asked") }
            assertEquals(none, assertIs<QuicConnect.NoAllowedNetwork>(refused).failure)
        }

    /** What else a first socket needs of the platform or of the application's memory, and a loop that stopped under the connect. */
    @Test
    fun whatASocketNeedsAndDoesNotGetIsAnsweredToo() =
        recordedBlocking<Unit> {
            val why = IllegalStateException("planted")
            for (missing in listOf(CoreLoopThreadRefused(why), SocketMemoryFailed(why))) {
                assertIs<QuicConnectionEnd.Network.SocketFailed>(endOf { throw missing }, "$missing")
                assertIs<QuicServe.Failed>(servedOrWhyNot<QuicConnection> { throw missing }, "$missing")
            }
            assertEquals(QuicConnectionEnd.Closed.ByUs.LoopStopped, endOf { throw CoreLoopsClosed(LoopEnd.Closed) })
            assertEquals(QuicConnectionEnd.Crashed(why), endOf { throw CoreLoopsClosed(LoopEnd.PassFailed(why)) })
            assertIs<QuicConnectionEnd.Network.SocketFailed>(endOf { throw CoreLoopsClosed(LoopEnd.ThreadRefused(why)) })
        }

    private suspend fun dialled(refusal: DatagramRefusal.OpenRefusal): QuicConnectionEnd =
        endOf {
            openClientLink(
                refusing(refusal),
                ANY,
                SocketPeer.Connected(PEER),
                SocketBuffers.Default,
                UdpBatching.Newest,
                FirstPin.Default,
                EVERY_ROUTE,
            )
            throw AssertionError("$refusal opened a socket")
        }

    private suspend fun endOf(connect: suspend () -> Nothing): QuicConnectionEnd = assertIs<QuicConnect.Failed>(answered { connect() }).end

    private fun refusing(refusal: DatagramRefusal.OpenRefusal) = LoopIo { links(refusal) }

    private fun links(refusal: DatagramRefusal.OpenRefusal): NativeLinks {
        val real = stack.platformLinks()
        return NativeLinks(Refuses(refusal, real.engine), real.probe, real.watch, real.clients)
    }

    private companion object {
        val PORT = Port(9)
        val ANY = PeerKey.v4(0, 0L)
        val PEER = PeerKey.v4(9, 0x7F000001L)
        val options =
            QuicClientOptions.Default
                .withApplicationProtocols(listOf(ApplicationProtocol("test")))
                .withCertificateCheck(QuicCertificateCheck.Skipped)
    }
}
