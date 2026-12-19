@file:OptIn(ExperimentalDatagramApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.quic.QuicCandidate
import com.ditchoom.quic.QuicConnect
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicRefusal
import com.ditchoom.quic.QuicServe
import com.ditchoom.quic.quiche.connectQuicOnCore
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.loop.SlabSource
import com.ditchoom.quic.quiche.core.testing.platformTlsConfig
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.core.udp.BatchLimits
import com.ditchoom.quic.quiche.serveQuicOnCore
import com.ditchoom.quic.quiche.toPathKey
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.IpFamily
import com.ditchoom.transport.ResolvedAddress
import com.ditchoom.udp.DatagramReadResult
import com.ditchoom.udp.UdpSocket
import com.ditchoom.udp.demultiplex
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * A lent channel carries one QUIC role at a time, and an io that never reached its loop neither reads the channel nor
 * keeps it.
 */
class CoreLentClaimTests {
    @Test
    fun aSecondConnectOrServeOnAHeldChannelIsRefusedTypedUntilTheFirstHasLetGo() =
        recordedBlocking {
            val shared = UdpSocket.bind(LENT_LOOPBACK, 0, bufferFactory = leakedMemory()).demultiplex(this)
            try {
                val (listener, handlers) = echoingListener(shared.quic)
                val at = QuicCandidate(ResolvedAddress(LENT_LOOPBACK, IpFamily.V4), 1)
                val connect = connectQuicOnCore(shared.quic, at, "localhost", coreTestOptions, LENT_WAIT, memory = leakedMemory())
                assertEquals<QuicRefusal>(QuicRefusal.InUse.Channel, assertIs<QuicConnect.Refused>(connect).refusal)
                val serve = serveQuicOnCore(shared.quic, platformTlsConfig(), coreTestOptions, memory = leakedMemory())
                assertEquals<QuicRefusal>(QuicRefusal.InUse.Channel, assertIs<QuicServe.Refused>(serve).refusal)
                handlers.cancel()
                listener.closeAll()
                // Free again once the listener's io has let go of the channel.
                assertTrue(eventually { claimable(shared.quic) }, "the closed listener gave the channel back")
                val (again, serving) = echoingListener(shared.quic)
                val client = connectCore(shared.localAddress.port)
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
            val shared = UdpSocket.bind(LENT_LOOPBACK, 0, bufferFactory = leakedMemory()).demultiplex(this)
            val sender = UdpSocket.bind(LENT_LOOPBACK, 0, bufferFactory = leakedMemory())
            val loops = LoopSet(1, stack = testNetStack)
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
                    ).ioOf(emptyList(), 0, 0, SocketRole.Client(SlabSource(BatchLimits(1, 1500), BufferPool.io))) { }
                lent.claim.entryFailed()
                sender.send(quicShaped(), shared.localAddress)
                val got = assertIs<DatagramReadResult.Received>(withTimeout(LENT_WAIT) { shared.quic.receive() })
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
        BufferPool.io.allocate(QUIC_SHAPED.bytes).apply {
            // A short header's first byte: QUIC in RFC 9443's table.
            writeByte(0x40)
            repeat(QUIC_SHAPED - 1) { writeByte(it.toByte()) }
            resetForRead()
        }

    private companion object {
        const val QUIC_SHAPED = 40
    }
}
