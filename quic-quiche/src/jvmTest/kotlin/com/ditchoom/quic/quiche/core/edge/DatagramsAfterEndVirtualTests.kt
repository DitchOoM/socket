@file:OptIn(ExperimentalIoApi::class, InternalIoApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramReceipt
import com.ditchoom.io.datagram.receiveEach
import com.ditchoom.quic.DatagramOptions
import com.ditchoom.quic.DatagramQueueLength
import com.ditchoom.quic.DatagramSupport
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.asEnd
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.QuicheConn
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * RFC 9221 datagrams a connection had received and no receive had taken when it ended are still read after the end,
 * oldest first, and then the receive answers with the connection's end: whether the peer closed, the connection idled
 * out or its own caller closed it, by a batch receive, a receive of each or a single receive, and by a receiver parked
 * when the end came. Every buffer the receive side made is freed exactly once, those no receive took included, and a
 * batch's datagrams stay its block's to read while the connection ends under it.
 */
class DatagramsAfterEndVirtualTests {
    private fun options(idle: IdleTimeout = (IdleTimeout.After.of(30.seconds) as IdleTimeout.After.Made.Ok).timeout) =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(ApplicationProtocol("test")))
            .withCertificateCheck(QuicCertificateCheck.Skipped)
            .withIdleTimeout(idle)
            .withPmtuDiscovery(PmtuDiscovery.Off)
            .withDatagrams(
                DatagramSupport.Enabled(
                    DatagramOptions.Default
                        .withRecvQueueLen(
                            (DatagramQueueLength.of(QUEUE) as DatagramQueueLength.Made.Ok).length,
                        ).withSendQueueLen((DatagramQueueLength.of(SEND_QUEUE) as DatagramQueueLength.Made.Ok).length),
                ),
            )

    @Test
    fun datagramsHeldWhenThePeerClosesAreReadAfterTheEndThenTheEnd() =
        VirtualPair.with(options()) { pair ->
            val receiver = pair.accept()
            send(pair, 1..COUNT)
            pair.client.connection.closeNow(QuicError.NoError)
            pair.runUntil { receiver.end() is EdgeEnd.Ended }
            assertEquals((1..COUNT).toList(), batchesAfterEnd(pair, receiver), "every datagram held at the end, in order")
        }

    @Test
    fun datagramsHeldWhenTheConnectionIdlesOutAreReadAfterTheEndThenTheEnd() =
        VirtualPair.with(options((IdleTimeout.After.of(2.seconds) as IdleTimeout.After.Made.Ok).timeout)) { pair ->
            val receiver = pair.accept()
            send(pair, 1..COUNT)
            pair.runUntil(within = 10.seconds) { receiver.end() is EdgeEnd.Ended }
            assertIs<ConnEnd.IdleTimeout>(assertIs<EdgeEnd.Ended>(receiver.end()).end)
            assertEquals((1..COUNT).toList(), batchesAfterEnd(pair, receiver), "every datagram held at the end, in order")
        }

    @Test
    fun datagramsHeldWhenItsOwnCallerClosesAreReadAfterTheEndByEachShape() =
        VirtualPair.with(options()) { pair ->
            val receiver = pair.accept()
            send(pair, 1..COUNT)
            receiver.closeNow(QuicError.NoError)
            pair.runUntil { receiver.end() is EdgeEnd.Ended }
            val datagrams = receiver.coreDatagrams
            val first = answered(pair) { datagrams.receiveDatagram() }
            val buffer = assertIs<SingleDatagramReceive.Received>(first, "a single receive takes the oldest").buffer
            assertEquals(1, buffer.readShort().toInt())
            buffer.freeIfNeeded()
            val each = ArrayList<Int>()
            val ended = answered(pair) { datagrams.receiveEach { each += it.payload.readShort().toInt() } }
            assertEquals((2..COUNT).toList(), each, "a receive of each takes the rest, in order")
            assertEndOf(receiver, ended)
            assertEndOf(
                receiver,
                assertIs<SingleDatagramReceive.Closed>(
                    answered(pair) {
                        datagrams.receiveDatagram()
                    },
                ).let { DatagramReceipt.Closed(it.end) },
            )
        }

    @Test
    fun theEndHoldsAtMostTheReceiveQueueTheNewestAndCountsWhatQuicheDropped() =
        VirtualPair.with(options()) { pair ->
            val receiver = pair.accept()
            send(pair, 1..FLOOD)
            pair.client.connection.closeNow(QuicError.NoError)
            pair.runUntil { receiver.end() is EdgeEnd.Ended }
            assertEquals(QUEUE, assertIs<EdgeEnd.Ended>(receiver.end()).held.datagrams.left(), "the end holds the receive queue")
            assertEquals((FLOOD - QUEUE).toLong(), receiver.counts.datagramsOverflowed, "the rest were dropped by quiche, counted")
            assertEquals((FLOOD - QUEUE + 1..FLOOD).toList(), batchesAfterEnd(pair, receiver), "the newest, in order")
        }

    @Test
    fun aReceiverOfEachParkedWhenTheEndArrivesGetsTheHeldDatagramsThenTheEnd() =
        VirtualPair.with(options(), serverApi = ::Unannounced) { pair ->
            val receiver = pair.accept()
            val each = ArrayList<Int>()
            val parked =
                async(start = CoroutineStart.UNDISPATCHED) {
                    receiver.coreDatagrams.receiveEach { each += it.payload.readShort().toInt() }
                }
            send(pair, 1..COUNT)
            assertFalse(parked.isCompleted, "the receiver is parked with the datagrams held in quiche")
            pair.client.connection.closeNow(QuicError.NoError)
            pair.runUntil { parked.isCompleted }
            assertEquals((1..COUNT).toList(), each)
            assertEndOf(receiver, parked.await())
        }

    @Test
    fun everyReceiveBufferIsFreedOnceTakenOrNotWhenTheCallerClosesTheEndedConnection() {
        val memory = FreeCountingFactory(BufferFactory.Default, setOf(FreeCountingFactory.Site.Core))
        VirtualPair.with(options(), serverFactory = memory) { pair ->
            val receiver = pair.accept()
            send(pair, 1..2)
            val first = ArrayList<Int>()
            val firstTwo =
                async(start = CoroutineStart.UNDISPATCHED) {
                    receiver.coreDatagrams.receiveEach {
                        first +=
                            it.payload.readShort().toInt()
                    }
                }
            pair.runFor(pair.oneWay * 2)
            assertEquals(listOf(1, 2), first)
            firstTwo.cancel()
            send(pair, 3..COUNT)
            pair.client.connection.closeNow(QuicError.NoError)
            pair.runUntil { receiver.end() is EdgeEnd.Ended }
            val one = assertIs<SingleDatagramReceive.Received>(answered(pair) { receiver.coreDatagrams.receiveDatagram() })
            assertEquals(3, one.buffer.readShort().toInt())
            one.buffer.freeIfNeeded()
            val closed = async(start = CoroutineStart.UNDISPATCHED) { receiver.close(QuicError.NoError) }
            pair.runUntil { closed.isCompleted }
            closed.await()
            assertTrue(answered(pair) { receiver.coreDatagrams.receiveEach { } } is DatagramReceipt.Closed)
        }
        val receiveSide = memory.edgeBuffers().filter { it.isReceiveSide() }
        assertTrue(receiveSide.isNotEmpty(), "the receive side made its buffers from the server's factory")
        val wrong = receiveSide.filter { it.frees.get() != 1 }
        assertTrue(wrong.isEmpty(), "receive buffers not freed exactly once:\n${wrong.joinToString("\n")}")
    }

    /** Datagrams read after the end until the receive answers with the end, which must be the connection's. */
    private suspend fun CoroutineScope.batchesAfterEnd(
        pair: VirtualPair,
        receiver: CoreConnection,
    ): List<Int> {
        val read = ArrayList<Int>()
        val closed = answered(pair) { receiver.coreDatagrams.receiveEach { read += it.payload.readShort().toInt() } }
        assertEndOf(receiver, closed)
        return read
    }

    /** What [receive] answered within a round trip: a receive after the end does not wait for the network. */
    private suspend fun <T> CoroutineScope.answered(
        pair: VirtualPair,
        receive: suspend () -> T,
    ): T {
        val got = async(start = CoroutineStart.UNDISPATCHED) { receive() }
        pair.runFor(pair.oneWay * 2)
        assertTrue(got.isCompleted, "the receive was answered")
        return got.await()
    }

    private fun assertEndOf(
        receiver: CoreConnection,
        got: DatagramReceipt.Closed,
    ) {
        val end = assertIs<EdgeEnd.Ended>(receiver.end()).end
        assertEquals("${publicEndOf(end).asEnd()}", "${got.end}", "the receive answers with the end other operations report")
    }

    /** The client sends one datagram numbered by each of [numbers], and the link carries them. */
    private suspend fun send(
        pair: VirtualPair,
        numbers: IntRange,
    ) {
        val channel = pair.client.connection.coreDatagrams
        for (n in numbers) {
            val payload = payloadOf(n)
            assertIs<DatagramAnswer.Queued>(channel.offer(payload), "send $n")
            payload.freeIfNeeded()
        }
        pair.runFor(pair.oneWay * 3)
    }

    private fun payloadOf(n: Int): PlatformBuffer =
        BufferPool.io.allocate(PAYLOAD.bytes).apply {
            writeShort(n.toShort())
            repeat(PAYLOAD - 2) { writeByte(0) }
            resetForRead()
        }

    /** The server's quiche, which never says a datagram is ready to read: a parked batch receiver stays parked. */
    private class Unannounced(
        api: QuicheApi,
    ) : QuicheApi by api {
        override fun hasReadableDgram(conn: QuicheConn): Boolean = false
    }

    private fun FreeCountingFactory.CountedBuffer.isReceiveSide(): Boolean =
        allocatedAt.any { frame -> RECEIVE_SIDE.any { frame.startsWith(it) } }

    private companion object {
        const val QUEUE = 16
        const val SEND_QUEUE = 256
        const val FLOOD = 3 * QUEUE
        const val COUNT = 6
        const val PAYLOAD = 32
        val RECEIVE_SIDE = listOf("DatagramBox.", "CoreDatagramChannel.")
        val CONN_FIELD = CoreConnection::class.java.getDeclaredField("conn").apply { isAccessible = true }
    }
}
