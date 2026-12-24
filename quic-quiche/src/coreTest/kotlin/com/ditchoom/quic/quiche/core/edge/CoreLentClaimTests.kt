@file:OptIn(ExperimentalDatagramApi::class, InternalDatagramLoopApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.BindTo
import com.ditchoom.address.Host
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.quic.QuicConnect
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicRefusal
import com.ditchoom.quic.QuicServe
import com.ditchoom.quic.quiche.connectQuicOnCore
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.loop.SlabSource
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.platformTlsConfig
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.core.udp.BatchLimits
import com.ditchoom.quic.quiche.link.LinkLedger
import com.ditchoom.quic.quiche.serveQuicOnCore
import com.ditchoom.quic.quiche.toPathKey
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testkit.udp.CopiedReceive
import com.ditchoom.testkit.udp.receiveCopied
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.udp.InternalDatagramLoopApi
import com.ditchoom.udp.UdpSocket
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
                val serve = serveQuicOnCore(shared.quic, platformTlsConfig(), coreTestOptions, memory = leakedMemory())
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
                val peers = onePeerOn(lent, sender.localAddress, sender.localAddress.toPathKey())
                // The io a setup made, and a raise right after: nobody closes it; the connect gives its claim back.
                StackSocket
                    .Lent(
                        lent,
                        peers,
                        shared.localAddress.toPathKey(),
                        BufferPool.io,
                    ).ioOf(SocketRole.Client(SlabSource(BatchLimits(1, 1500), BufferPool.io), LinkLedger())) { }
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

    private fun quicShaped() =
        BufferFactory.deterministic().allocate(QUIC_SHAPED.bytes).apply {
            // A short header's first byte: QUIC in RFC 9443's table.
            writeByte(0x40)
            repeat(QUIC_SHAPED - 1) { writeByte(it.toByte()) }
            resetForRead()
        }

    private companion object {
        const val QUIC_SHAPED = 40
    }
}
