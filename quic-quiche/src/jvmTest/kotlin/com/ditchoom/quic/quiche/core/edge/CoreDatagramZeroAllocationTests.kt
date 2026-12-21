@file:OptIn(ExperimentalIoApi::class, InternalIoApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramHandler
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.io.datagram.ReceiveStep
import com.ditchoom.quic.DatagramOptions
import com.ditchoom.quic.DatagramQueueLength
import com.ditchoom.quic.DatagramSupport
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.PeerVerification
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicOptions
import com.ditchoom.testshared.AllocationWindows
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A QUIC datagram through the shared `Datagrams.OnePeer` allocates nothing in steady state, on the sender's thread and on the
 * receiver's. The send is the public `send`, queued or refused at a full queue. The receive is one step per datagram of a batch the
 * connection already lent, with one handler held for the whole run, as `receiveEach` holds it: the step that finds the batch read
 * out and parks costs an operation and its answer, once per batch, and is reported apart. Each window is measured in several
 * rounds and judged by its least, as the core's other gates: a send's own allocation recurs every round, HotSpot's once-per-class
 * work on the thread does not.
 */
class CoreDatagramZeroAllocationTests {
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
                            (DatagramQueueLength.of(HELD) as DatagramQueueLength.Made.Ok).length,
                        ).withSendQueueLen((DatagramQueueLength.of(DEPTH) as DatagramQueueLength.Made.Ok).length),
                ),
            )

    @Test
    fun aDatagramSentAndReceivedAllocatesNothing() =
        VirtualPair.with(options) { pair ->
            val receiver = pair.accept().coreDatagrams
            val sender = pair.client.connection.coreDatagrams
            val payload = payloadOf(SMALL)
            var seen = 0L
            val handler = DatagramHandler { seen += it.payload.remaining }
            val self = Thread.currentThread().id
            val sent = LongArray(ROUNDS)
            val refused = LongArray(ROUNDS)
            val received = LongArray(ROUNDS)
            val parking = LongArray(ROUNDS)
            repeat(WARM_ROUNDS + ROUNDS) { round ->
                val before = AllocationWindows.allocatedBytes(self)
                var queued = 0
                while (sender.send(payload) === DatagramSend.Sent) queued++
                val full = AllocationWindows.allocatedBytes(self)
                repeat(REFUSED) { sender.send(payload) }
                val after = AllocationWindows.allocatedBytes(self)
                assertEquals(DEPTH, queued, "the queue was empty when the sends began")
                pair.runFor(100.milliseconds)
                repeat(HELD / DEPTH - 1) {
                    repeat(DEPTH) { sender.send(payload) }
                    pair.runFor(100.milliseconds)
                }
                // The first step finds nothing lent and parks until the connection hands over what it holds.
                val parkedBefore = AllocationWindows.allocatedBytes(self)
                val first = async(start = CoroutineStart.UNDISPATCHED) { receiver.receiveStep(handler) }
                pair.runUntil { first.isCompleted }
                assertSame(ReceiveStep.Delivered, first.await())
                val parkedAfter = AllocationWindows.allocatedBytes(self)
                val receiveBefore = AllocationWindows.allocatedBytes(self)
                var steps = 0
                var undelivered = 0
                while (steps < HELD - 1) {
                    // Not assertSame: kotlin.test looks its asserter up on every call (a 24 B iterator, which only C2 removes).
                    if (receiver.receiveStep(handler) !== ReceiveStep.Delivered) undelivered++
                    steps++
                }
                val receiveAfter = AllocationWindows.allocatedBytes(self)
                assertEquals(0, undelivered, "every step of the batch delivered")
                if (round >= WARM_ROUNDS) {
                    val i = round - WARM_ROUNDS
                    sent[i] = full - before
                    refused[i] = after - full
                    parking[i] = parkedAfter - parkedBefore
                    received[i] = receiveAfter - receiveBefore
                }
                pair.runFor(100.milliseconds)
            }
            println(
                "[quic datagram zero allocation] $DEPTH sends: ${sent.joinToString()} B; $REFUSED refused: ${refused.joinToString()} B; " +
                    "${HELD - 1} receive steps: ${received.joinToString()} B; the parking step with its pair run: ${parking.joinToString()} B",
            )
            assertEquals(0L, sent.min(), "$DEPTH sends, rounds ${sent.joinToString()} B")
            assertEquals(0L, refused.min(), "$REFUSED refused sends, rounds ${refused.joinToString()} B")
            assertEquals(0L, received.min(), "${HELD - 1} receive steps, rounds ${received.joinToString()} B")
            assertEquals(true, seen > 0)
            payload.freeIfNeeded()
        }

    private fun payloadOf(size: Int): PlatformBuffer =
        BufferPool.io.allocate(size.bytes).apply {
            repeat(size) { writeByte(it.toByte()) }
            resetForRead()
        }

    private companion object {
        const val DEPTH = 64

        /** What the receiver holds, in one lent batch, when its steps are measured: under the connection's lend window. */
        const val HELD = 192
        const val SMALL = 64
        const val REFUSED = 10_000
        const val WARM_ROUNDS = 60
        const val ROUNDS = 8
    }
}
