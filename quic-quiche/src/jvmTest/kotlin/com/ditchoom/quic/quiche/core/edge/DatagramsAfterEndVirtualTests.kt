@file:OptIn(ExperimentalDatagramApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.quic.DatagramOptions
import com.ditchoom.quic.DatagramReceive
import com.ditchoom.quic.DatagramSend
import com.ditchoom.quic.DatagramSupport
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.PeerVerification
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicDatagramBatch
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.forEach
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.QuicheConn
import com.ditchoom.quic.quiche.core.conn.CallerPlace
import com.ditchoom.quic.quiche.core.conn.Conn
import com.ditchoom.quic.quiche.core.conn.EndWork
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.receiveEach
import com.ditchoom.transport.ExperimentalDatagramApi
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
    private fun options(idle: IdleTimeout = IdleTimeout.After(30.seconds)) =
        QuicOptions(
            applicationProtocols = listOf(ApplicationProtocol("test")),
            peerVerification = PeerVerification.Skipped,
            idleTimeout = idle,
            pmtuDiscovery = PmtuDiscovery.Off,
            datagrams = DatagramSupport.Enabled(DatagramOptions.Default.withRecvQueueLen(QUEUE).withSendQueueLen(SEND_QUEUE)),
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
        VirtualPair.with(options(IdleTimeout.After(2.seconds))) { pair ->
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
            val ended = answered(pair) { receiver.public().datagrams.receiveEach { each += readShort().toInt() } }
            assertEquals((2..COUNT).toList(), each, "a receive of each takes the rest, in order")
            assertEndOf(receiver, ended)
            assertEndOf(receiver, answered(pair) { datagrams.receiveDatagram() }.let(::publicOf))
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
    fun aBatchReceiverParkedWhenTheEndArrivesGetsTheHeldDatagramsThenTheEnd() =
        VirtualPair.with(options(), serverApi = ::Unannounced) { pair ->
            val receiver = pair.accept()
            val datagrams = receiver.public().datagrams
            val parked = async(start = CoroutineStart.UNDISPATCHED) { datagrams.receiveBatch(::numbers) }
            send(pair, 1..COUNT)
            assertFalse(parked.isCompleted, "the receiver is parked with the datagrams held in quiche")
            pair.client.connection.closeNow(QuicError.NoError)
            pair.runUntil { receiver.end() is EdgeEnd.Ended }
            pair.runUntil { parked.isCompleted }
            assertEquals((1..COUNT).toList(), assertIs<DatagramReceive.Batch<List<Int>>>(parked.await()).value)
            assertEndOf(receiver, answered(pair) { datagrams.receiveBatch(::numbers) })
        }

    @Test
    fun aReceiverOfEachParkedWhenTheEndArrivesGetsTheHeldDatagramsThenTheEnd() =
        VirtualPair.with(options(), serverApi = ::Unannounced) { pair ->
            val receiver = pair.accept()
            val each = ArrayList<Int>()
            val parked =
                async(start = CoroutineStart.UNDISPATCHED) {
                    receiver.public().datagrams.receiveEach { each += readShort().toInt() }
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
            assertEquals(
                listOf(1, 2),
                assertIs<DatagramReceive.Batch<List<Int>>>(
                    answered(pair) {
                        receiver.public().datagrams.receiveBatch(::numbers)
                    },
                ).value,
            )
            send(pair, 3..COUNT)
            pair.client.connection.closeNow(QuicError.NoError)
            pair.runUntil { receiver.end() is EdgeEnd.Ended }
            val one = answered(pair) { receiver.coreDatagrams.receiveDatagram() }
            assertEquals(3, assertIs<SingleDatagramReceive.Received>(one).buffer.readShort().toInt())
            one.buffer.freeIfNeeded()
            val closed = async(start = CoroutineStart.UNDISPATCHED) { receiver.close(QuicError.NoError) }
            pair.runUntil { closed.isCompleted }
            closed.await()
            assertEndOf(receiver, answered(pair) { receiver.public().datagrams.receiveBatch(::numbers) })
        }
        val receiveSide = memory.edgeBuffers().filter { it.isReceiveSide() }
        assertTrue(receiveSide.isNotEmpty(), "the receive side made its buffers from the server's factory")
        val wrong = receiveSide.filter { it.frees.get() != 1 }
        assertTrue(wrong.isEmpty(), "receive buffers not freed exactly once:\n${wrong.joinToString("\n")}")
    }

    @Test
    fun aBatchsDatagramsStayItsBlocksWhileTheConnectionEndsUnderIt() {
        val memory = FreeCountingFactory(BufferFactory.Default, setOf(FreeCountingFactory.Site.Core))
        VirtualPair.with(options(), serverFactory = memory) { pair ->
            val receiver = pair.accept()
            send(pair, 1..COUNT)
            val conn = CONN_FIELD.get(receiver) as Conn
            val seen =
                answered(pair) {
                    receiver.public().datagrams.receiveBatch { batch ->
                        // The end runs here, in place, while the block holds the batch.
                        conn.submit(EndWork(ConnEnd.LoopStopped), CallerPlace.MayEnter)
                        assertIs<EdgeEnd.Ended>(receiver.end(), "the end ran inside the block")
                        val frees = (0 until batch.size).map { (batch[it] as FreeCountingFactory.CountedBuffer).frees.get() }
                        Pair(numbers(batch), frees)
                    }
                }
            val (read, frees) = assertIs<DatagramReceive.Batch<Pair<List<Int>, List<Int>>>>(seen).value
            assertEquals((1..COUNT).toList(), read, "the block read its batch after the end")
            assertTrue(frees.all { it == 0 }, "no datagram of the batch was freed under its block: $frees")
            assertEndOf(receiver, answered(pair) { receiver.public().datagrams.receiveBatch(::numbers) })
            val closed = async(start = CoroutineStart.UNDISPATCHED) { receiver.close(QuicError.NoError) }
            pair.runUntil { closed.isCompleted }
        }
        val wrong = memory.edgeBuffers().filter { it.isReceiveSide() && it.frees.get() != 1 }
        assertTrue(wrong.isEmpty(), "receive buffers not freed exactly once:\n${wrong.joinToString("\n")}")
    }

    /** Batches read after the end until the receive answers with the end, which must be the connection's. */
    private suspend fun CoroutineScope.batchesAfterEnd(
        pair: VirtualPair,
        receiver: CoreConnection,
    ): List<Int> {
        val datagrams = receiver.public().datagrams
        val read = ArrayList<Int>()
        while (true) {
            when (val got = answered(pair) { datagrams.receiveBatch(::numbers) }) {
                is DatagramReceive.Batch -> read += got.value
                is DatagramReceive.NotReceived -> {
                    assertEndOf(receiver, got)
                    return read
                }
            }
        }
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
        got: DatagramReceive<*>,
    ) {
        val end = assertIs<EdgeEnd.Ended>(receiver.end()).end
        val ended = assertIs<DatagramReceive.NotReceived.Unavailable.ConnectionEnded>(got, "the receive answers with the end")
        assertEquals(publicEndOf(end), ended.end, "the end other operations report")
    }

    private fun publicOf(got: SingleDatagramReceive): DatagramReceive<Nothing> =
        when (got) {
            is SingleDatagramReceive.Received -> error("a datagram after every held one was taken: ${got.buffer}")
            is SingleDatagramReceive.NotReceived.ReceiverBusy -> DatagramReceive.NotReceived.ReceiverBusy
            is SingleDatagramReceive.NotReceived.Unavailable.NotNegotiated -> DatagramReceive.NotReceived.Unavailable.NotNegotiated
            is SingleDatagramReceive.NotReceived.Unavailable.ConnectionEnded ->
                DatagramReceive.NotReceived.Unavailable.ConnectionEnded(got.end)
        }

    private fun numbers(batch: QuicDatagramBatch): List<Int> {
        val out = ArrayList<Int>(batch.size)
        batch.forEach { out += numberOf(it) }
        return out
    }

    private fun numberOf(datagram: ReadBuffer): Int = datagram.readShort().toInt()

    /** The client sends one datagram numbered by each of [numbers], and the link carries them. */
    private suspend fun send(
        pair: VirtualPair,
        numbers: IntRange,
    ) {
        val channel = pair.client.connection.coreDatagrams
        for (n in numbers) {
            val payload = payloadOf(n)
            assertIs<DatagramSend.Queued>(channel.send(payload), "send $n")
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
