@file:OptIn(ExperimentalDatagramApi::class, InternalDatagramLoopApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.AllowedNetworks
import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.Host
import com.ditchoom.address.InterfaceKind
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.ReceiveResult
import com.ditchoom.leakkit.leaked
import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.quic.Alpn
import com.ditchoom.quic.QuicConnect
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicRefusal
import com.ditchoom.quic.QuicServe
import com.ditchoom.quic.forServer
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.quic.quiche.ToOnePeer
import com.ditchoom.quic.quiche.bindQuic
import com.ditchoom.quic.quiche.connectQuic
import com.ditchoom.quic.quiche.connectQuicOnCore
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.nativeBytes
import com.ditchoom.quic.quiche.core.testing.platformTlsConfig
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.core.udp.BatchLimits
import com.ditchoom.quic.quiche.core.udp.ReceiveBatch
import com.ditchoom.quic.quiche.core.udp.SocketTicket
import com.ditchoom.quic.quiche.link.LinkLedger
import com.ditchoom.quic.quiche.serveQuicOnCore
import com.ditchoom.quic.quiche.toPeerKey
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testkit.udp.CopiedReceive
import com.ditchoom.testkit.udp.receiveCopied
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.NotBound
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.Unreachable
import com.ditchoom.transport.connectionScope
import com.ditchoom.transport.network.withNetworks
import com.ditchoom.udp.InternalDatagramLoopApi
import com.ditchoom.udp.UdpSocket
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

private val realClock = RealClock(RealTime.LoopbackSocket)

/**
 * A lent channel carries one QUIC role at a time, and an io that never reached its loop neither reads the channel nor
 * keeps it.
 */
class CoreLentClaimTests {
    /** Each connect over a channel to one peer makes a view of its own of it: the channel under both is claimed once. */
    @Test
    fun aChannelToOnePeerIsClaimedOnceWhoeverViewsIt() =
        recordedBlocking<Unit> {
            val channel = UdpSocket.connect(Dial(LENT_LOOPBACK, 9), bufferFactory = leakedMemory())
            try {
                val first = ToOnePeer(channel)
                assertIs<Claimed.Lent>(LentChannels.claim(first))
                assertEquals<Claimed>(Claimed.InUse, LentChannels.claim(ToOnePeer(channel)))
                LentChannels.release(first)
                val second = ToOnePeer(channel)
                assertIs<Claimed.Lent>(LentChannels.claim(second))
                LentChannels.release(second)
            } finally {
                channel.close()
            }
        }

    /** The channel is where its owner bound it, so a config that names its networks is refused on it, either way, and the channel stays free. */
    @Test
    fun aChoiceOfNetworksIsRefusedOnAChannelThatIsBound() =
        recordedBlocking<Unit> {
            val channel = UdpSocket.bind(BindTo.at(IpAddress(LENT_LOOPBACK), LocalPort.Ephemeral), bufferFactory = leakedMemory())
            try {
                connectionScope(TransportConfig.Default.leaked().withNetworks(AllowedNetworks.only(InterfaceKind.Wifi))) {
                    val bound = bindQuic(Quiche, channel, Alpn("relay"), platformTlsConfig(), coreTestOptions.forServer())
                    val whyNot = assertIs<NotBound>(bound.fold({ error("bound") }, { it }))
                    assertIs<TransportFailure.Listen.ChoosesNoNetwork>(whyNot.why)
                    val peer = SocketAddress(IpAddress("192.0.2.1"), Port(443))
                    val connected = connectQuic(Quiche, channel, peer, Host("localhost"), Alpn("relay"), coreTestOptions)
                    val whyNotConnected = assertIs<Unreachable>(connected.fold({ error("connected") }, { it }))
                    assertIs<TransportFailure.Connect.NoAllowedNetwork>(whyNotConnected.why)
                }
                assertTrue(claimable(channel))
            } finally {
                channel.close()
            }
        }

    @Test
    fun aSecondConnectOrServeOnAHeldChannelIsRefusedTypedUntilTheFirstHasLetGo() =
        recordedBlocking<Unit> {
            val shared =
                UdpSocket
                    .bind(
                        BindTo.at(IpAddress(LENT_LOOPBACK), LocalPort.Ephemeral),
                        bufferFactory = leakedMemory(),
                    ).shareQuic(this)
            try {
                val (listener, handlers) = echoingListener(shared.quic)
                val at = SocketAddress(IpAddress(LENT_LOOPBACK), Port(1))
                val connect =
                    connectQuicOnCore(
                        shared.quic,
                        at,
                        Host("localhost"),
                        coreTestOptions,
                        LENT_WAIT,
                        realClock.clocks,
                        memory = leakedMemory(),
                    )
                assertEquals<QuicRefusal>(QuicRefusal.InUse.Channel, assertIs<QuicConnect.Refused>(connect).refusal)
                val serve = serveQuicOnCore(shared.quic, platformTlsConfig(), coreTestOptions.forServer(), memory = leakedMemory())
                assertEquals<QuicRefusal>(QuicRefusal.InUse.Channel, assertIs<QuicServe.Refused>(serve).refusal)
                handlers.cancel()
                listener.closeAll()
                // Free again once the listener's io has let go of the channel.
                assertTrue(eventually { claimable(shared.quic) }, "the closed listener gave the channel back")
                val (again, serving) = echoingListener(shared.quic)
                val client = connectCore(realClock, shared.localAddress.port.number, loops = realClock.loops)
                assertSharedPortEchoes(client.connection.public(), 0)
                client.connection.closeNow(QuicError.NoError)
                serving.cancel()
                again.closeAll()
            } finally {
                shared.close()
            }
        }

    @Test
    fun anIoThatNeverReachedItsLoopNeitherReadsTheChannelNorKeepsIt() =
        recordedBlocking {
            val shared =
                UdpSocket
                    .bind(
                        BindTo.at(IpAddress(LENT_LOOPBACK), LocalPort.Ephemeral),
                        bufferFactory = leakedMemory(),
                    ).shareQuic(this)
            val sender = UdpSocket.bind(BindTo.at(IpAddress(LENT_LOOPBACK), LocalPort.Ephemeral), bufferFactory = leakedMemory())
            val loops = LoopSet(1, clock = realClock, stack = testNetStack)
            try {
                val lent = lentChannelOf(shared.quic)
                val peers = onePeerOn(lent, sender.localAddress, sender.localAddress.toPeerKey())
                // The io a setup made, and a raise right after: nobody closes it; the connect gives its claim back.
                StackSocket
                    .Lent(
                        lent,
                        peers,
                        shared.localAddress.toPeerKey(),
                        BufferPool.io,
                    ).ioOf(LinkLedger()) { }
                lent.claim.entryFailed()
                sender.send(shared.localAddress, quicShaped())
                val got = assertIs<CopiedReceive.Received>(withTimeout(LENT_WAIT) { shared.quic.receiveCopied() })
                assertEquals(QUIC_SHAPED, got.datagram.payload.remaining(), "the caller reads its own channel")
                got.datagram.payload.freeIfNeeded()
                assertTrue(claimable(shared.quic), "the claim was given back")
            } finally {
                loops.close()
                sender.close()
                shared.close()
            }
        }

    /**
     * What a lent client hears is its peer's, by the one key quiche knows the peer by, whatever key the arriving address itself would make
     * (an IPv6 one can name its zone where the key holds an index).
     */
    @Test
    fun aLentClientReportsItsPeersOwnKeyWhateverFormTheAddressArrivedIn() =
        recordedBlocking {
            val shared =
                UdpSocket
                    .bind(BindTo.at(IpAddress(LENT_LOOPBACK), LocalPort.Ephemeral), bufferFactory = leakedMemory())
                    .shareQuic(this)
            val sender = UdpSocket.bind(BindTo.at(IpAddress(LENT_LOOPBACK), LocalPort.Ephemeral), bufferFactory = leakedMemory())
            val news = Channel<Unit>(Channel.CONFLATED)
            val known = PeerKey.v6(sender.localAddress.port.number, 0L, 1L, scope = 7)
            val lent = lentChannelOf(shared.quic)
            val io =
                StackSocket
                    .Lent(lent, onePeerOn(lent, sender.localAddress, known), shared.localAddress.toPeerKey(), BufferPool.io)
                    .ioOf(LinkLedger()) { news.trySend(Unit) }
                    .io
            try {
                io.placed()
                sender.send(shared.localAddress, quicShaped())
                val batch = ReceiveBatch(nativeBytes(BATCH * DATAGRAM), BatchLimits(BATCH, DATAGRAM))
                withTimeout(LENT_WAIT) {
                    while (io.receive(SocketTicket.FIRST, batch) is ReceiveResult.Empty) news.receive()
                }
                assertEquals(1, batch.count)
                assertEquals(QUIC_SHAPED, batch.lengthAt(0))
                assertEquals(known, batch.fromAt(0))
                batch.release()
            } finally {
                io.close()
                sender.close()
                shared.close()
            }
        }

    /** A lent server makes no address object for a sender, so the bits it reads must be the key every other way makes of that address. */
    @Test
    fun aSendersBitsAreTheKeyItsAddressMakes() {
        val batch = ReceiveBatch(nativeBytes(DATAGRAM), BatchLimits(1, DATAGRAM))
        for (text in listOf("127.0.0.1", "192.0.2.1", "::1", "::ffff:192.0.2.1", "fe80::1%7", "fe80::1%none-such", "2001:db8::1")) {
            val address = SocketAddress(IpAddress(text), Port(4433))
            batch.fill(0, 0, 1)
            batch.cameFrom(0, address)
            assertEquals(address.toPeerKey(), batch.fromAt(0), text)
            batch.release()
        }
    }

    private fun quicShaped() =
        BufferFactory.deterministic().allocate(QUIC_SHAPED.bytes).apply {
            // A short header's first byte: QUIC in RFC 9443's table.
            writeByte(0x40)
            repeat(QUIC_SHAPED - 1) { writeByte(it.toByte()) }
            resetForRead()
        }

    private companion object {
        const val QUIC_SHAPED = 40
        const val BATCH = 4
        const val DATAGRAM = 1500
    }
}
