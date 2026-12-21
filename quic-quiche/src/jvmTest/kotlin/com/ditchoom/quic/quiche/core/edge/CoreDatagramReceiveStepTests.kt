@file:OptIn(ExperimentalIoApi::class, InternalIoApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.Lent
import com.ditchoom.io.LentAfterScope
import com.ditchoom.io.datagram.DatagramCloseReason
import com.ditchoom.io.datagram.DatagramHandler
import com.ditchoom.io.datagram.DatagramReceipt
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.io.datagram.ReceiveStep
import com.ditchoom.io.datagram.ReceivedDatagram
import com.ditchoom.io.datagram.receive
import com.ditchoom.quic.DatagramOptions
import com.ditchoom.quic.DatagramQueueLength
import com.ditchoom.quic.DatagramSupport
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.PeerVerification
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicOptions
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * The receive side of the core's `Datagrams.OnePeer`, step by step over a virtual link: a step takes one datagram, oldest first, as a
 * view valid inside the handler; a second receiver is turned away; a handler that throws lets go of the rest of what the
 * connection lent; closing the flow wakes a parked receive and leaves the connection up.
 */
class CoreDatagramReceiveStepTests {
    private val options =
        QuicOptions.Default
            .withApplicationProtocols(listOf(ApplicationProtocol("test")))
            .withPeerVerification(PeerVerification.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(30.seconds) as IdleTimeout.After.Made.Ok).timeout)
            .withPmtuDiscovery(PmtuDiscovery.Off)
            .withDatagrams(
                DatagramSupport.Enabled(
                    DatagramOptions.Default
                        .withRecvQueueLen(
                            (DatagramQueueLength.of(QUEUE) as DatagramQueueLength.Made.Ok).length,
                        ).withSendQueueLen((DatagramQueueLength.of(QUEUE) as DatagramQueueLength.Made.Ok).length),
                ),
            )

    @Test
    fun stepsDeliverTheHeldDatagramsOldestFirstOneEach() =
        VirtualPair.with(options) { pair ->
            val receiver = pair.accept().coreDatagrams
            send(pair, 1..COUNT)
            val read = ArrayList<Int>()
            val handler = DatagramHandler { read += it.payload.readShort().toInt() }
            repeat(COUNT) { assertSame(ReceiveStep.Delivered, receiver.receiveStep(handler)) }
            assertEquals((1..COUNT).toList(), read)
        }

    @Test
    fun aReceivedDatagramIsAViewThatEndsWithItsHandler() =
        VirtualPair.with(options) { pair ->
            val receiver = pair.accept().coreDatagrams
            send(pair, 1..1)

            class Escaped(
                val datagram: ReceivedDatagram,
                val bytes: Lent,
                val kept: PlatformBuffer,
            )
            val escaped = assertIs<DatagramReceipt.Received<Escaped>>(receiver.receive { Escaped(it, it.payload, it.copy()) }).value
            assertEquals(PAYLOAD, escaped.kept.remaining(), "copy() keeps the bytes past the handler")
            escaped.kept.freeIfNeeded()
            assertFailsWith<LentAfterScope> { escaped.datagram.payload.remaining }
            assertFailsWith<LentAfterScope> { escaped.bytes.readShort() }
        }

    @Test
    fun aSecondReceiverWhileOneIsParkedIsOverlapped() =
        VirtualPair.with(options) { pair ->
            val receiver = pair.accept().coreDatagrams
            val handler = DatagramHandler { }
            val parked = async(start = CoroutineStart.UNDISPATCHED) { receiver.receiveStep(handler) }
            assertFalse(parked.isCompleted, "nothing was sent: the receive waits")
            assertSame(ReceiveStep.Overlapped, receiver.receiveStep(handler))
            send(pair, 1..1)
            pair.runUntil { parked.isCompleted }
            assertSame(ReceiveStep.Delivered, parked.await())
        }

    @Test
    fun aHandlerThatThrowsLetsGoOfTheRestOfTheLentDatagramsAndTheNextStepWaitsForNewOnes() =
        VirtualPair.with(options) { pair ->
            val receiver = pair.accept().coreDatagrams
            send(pair, 1..COUNT)
            val boom = IllegalStateException("the handler's own")
            val thrown = assertFailsWith<IllegalStateException> { receiver.receiveStep(DatagramHandler { throw boom }) }
            assertSame(boom, thrown)
            val seen = ArrayList<Int>()
            val handler = DatagramHandler { seen += it.payload.readShort().toInt() }
            val next = async(start = CoroutineStart.UNDISPATCHED) { receiver.receiveStep(handler) }
            assertFalse(next.isCompleted, "what the connection lent is gone: the step waits for a new datagram")
            send(pair, 100..100)
            pair.runUntil { next.isCompleted }
            assertSame(ReceiveStep.Delivered, next.await())
            assertEquals(listOf(100), seen)
        }

    @Test
    fun closingTheFlowWakesAParkedReceiveAndLeavesTheConnectionUp() =
        VirtualPair.with(options) { pair ->
            val serverSide = pair.accept()
            val receiver = serverSide.coreDatagrams
            val parked = async(start = CoroutineStart.UNDISPATCHED) { receiver.receiveStep(DatagramHandler { }) }
            assertFalse(parked.isCompleted)
            receiver.close()
            pair.runUntil { parked.isCompleted }
            val closed = assertIs<DatagramReceipt.Closed>(parked.await())
            assertSame(DatagramCloseReason.Normal, closed.reason)
            assertFalse(receiver.isOpen)
            val late = payloadOf(1)
            assertSame(DatagramSend.Dropped.Closed, receiver.send(late))
            late.freeIfNeeded()
            assertIs<EdgeEnd.Open>(serverSide.end(), "the connection goes on")
            assertTrue(
                assertIs<DatagramReceipt.Closed>(receiver.receive { }).reason === DatagramCloseReason.Normal,
                "every later receive is closed",
            )
        }

    private suspend fun send(
        pair: VirtualPair,
        numbers: IntRange,
    ) {
        val channel = pair.client.connection.coreDatagrams
        for (n in numbers) {
            val payload = payloadOf(n)
            assertSame(DatagramSend.Sent, channel.send(payload), "send $n")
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

    private companion object {
        const val QUEUE = 16
        const val COUNT = 6
        const val PAYLOAD = 32
    }
}
