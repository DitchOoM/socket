@file:OptIn(ExperimentalDatagramApi::class, ExperimentalAtomicApi::class, InternalDatagramLoopApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.quic.DatagramOptions
import com.ditchoom.quic.DatagramQueueLength
import com.ditchoom.quic.DatagramSupport
import com.ditchoom.quic.QuicConnectionStats
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicStatsRead
import com.ditchoom.quic.forServer
import com.ditchoom.quic.quiche.DatagramRefusal
import com.ditchoom.quic.quiche.QuicDatagramRefused
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.core.udp.BatchSent
import com.ditchoom.quic.quiche.core.udp.EndpointLinks
import com.ditchoom.quic.quiche.core.udp.SendBatch
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testkit.udp.CopiedReceive
import com.ditchoom.testkit.udp.receiveCopied
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.udp.InternalDatagramLoopApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.ToConvert)

/**
 * What a connection's statistics say of the datagrams it could not carry: those its sender was refused because the send
 * queue was full, and those its receiver dropped because the receive queue was full.
 */
class CoreDatagramStatsTests {
    private val loops = LoopSet(1, clock = realClock, stack = testNetStack)

    @AfterTest
    fun closeLoops() = loops.close()

    /** Whether the receiving endpoint's datagrams reach the network: while they do not, the sender hears no acknowledgement. */
    private sealed interface Acks {
        data object Flowing : Acks

        data object Withheld : Acks
    }

    private class WithholdingAcks(
        private val real: EndpointLinks,
        private val acks: AtomicReference<Acks>,
    ) : EndpointLinks by real {
        override fun send(batch: SendBatch): BatchSent =
            when (acks.load()) {
                Acks.Flowing -> real.send(batch)
                Acks.Withheld -> BatchSent.All
            }
    }

    @Test
    fun aBurstWhileTheConnectionIsBusyIsTakenUpToTheWholeSendQueue() =
        recordedBlocking {
            val options =
                coreTestOptions.withDatagrams(
                    DatagramSupport.Enabled(
                        DatagramOptions.Default.withSendQueueLen(
                            (DatagramQueueLength.of(SEND_QUEUE) as DatagramQueueLength.Made.Ok).length,
                        ),
                    ),
                )
            val stall = AtomicReference<Stall>(Stall.Off)
            val serverSide = CompletableDeferred<CoreConnection>()
            withCoreServer(realClock, options = options.forServer(), onConnection = { serverSide.complete(it) }) { server ->
                val client = connectCore(realClock, server.port, loops = loops, options = options, wrapIo = { StallingIo(it, stall) })
                try {
                    val channel = client.connection.datagramChannel()
                    stall.store(Stall.Armed)
                    send(channel)
                    stall.awaitHolding(WAIT)
                    // The loop is held in the write the first send woke: nothing the burst queues reaches quiche meanwhile.
                    // The first datagram still holds a place, or was already written into the held packet and left.
                    var burst = 0L
                    try {
                        repeat(ATTEMPTS - 1) {
                            try {
                                send(channel)
                                burst++
                            } catch (full: QuicDatagramRefused) {
                                assertIs<DatagramRefusal.QueueFull>(full.refusal)
                            }
                        }
                    } finally {
                        stall.store(Stall.Released)
                    }
                    assertTrue(
                        burst in SEND_QUEUE - 1..SEND_QUEUE,
                        "a send queue holding fewer than its depth refuses none: the burst got $burst of $SEND_QUEUE",
                    )
                    val accepted = burst + 1
                    val receiving = withTimeout(WAIT) { serverSide.await() }
                    withTimeout(WAIT) { readStatsUntil(receiving) { it.datagramsReceived == accepted } }
                    val sent = withTimeout(WAIT) { readStatsUntil(client.connection) { it.datagramsSent == accepted } }
                    assertEquals(ATTEMPTS - accepted, sent.datagramDrops.refusedQueueFull)
                } finally {
                    stall.store(Stall.Released)
                    client.connection.close(QuicError.NoError)
                }
            }
        }

    @Test
    fun aSenderThatOverrunsItsQueueAndASlowReceiverAreCountedInTheirStats() =
        recordedBlocking {
            val options =
                coreTestOptions.withDatagrams(
                    DatagramSupport.Enabled(
                        DatagramOptions.Default
                            .withRecvQueueLen(
                                (DatagramQueueLength.of(RECV_QUEUE) as DatagramQueueLength.Made.Ok).length,
                            ).withSendQueueLen((DatagramQueueLength.of(SEND_QUEUE) as DatagramQueueLength.Made.Ok).length),
                    ),
                )
            val acks = AtomicReference<Acks>(Acks.Flowing)
            val serverSide = CompletableDeferred<CoreConnection>()
            val everythingArrived = CompletableDeferred<Unit>()
            val delivered = CompletableDeferred<Long>()
            withCoreServer(realClock, options = options.forServer(), wrapIo = { WithholdingAcks(it, acks) }, onConnection = { connection ->
                serverSide.complete(connection)
                // The receiver reads nothing until everything the sender sent has reached its connection: as slow as a receiver gets.
                everythingArrived.await()
                try {
                    val channel = connection.datagramChannel()
                    val read = assertIs<QuicStatsRead.Read>(connection.stats()).stats
                    val kept = read.datagramsReceived - read.datagramDrops.receiveQueue
                    repeat(kept.toInt()) {
                        withTimeout(WAIT) { assertIs<CopiedReceive.Received>(channel.receiveCopied()).datagram.payload.freeIfNeeded() }
                    }
                    // Nothing more is waiting: what the queue kept is what was received less what it dropped.
                    assertFailsWith<TimeoutCancellationException> { withTimeout(QUIET) { channel.receiveCopied() } }
                    delivered.complete(kept)
                } catch (failed: Throwable) {
                    delivered.completeExceptionally(failed)
                }
            }) { server ->
                val client = connectCore(realClock, server.port, loops = loops, options = options)
                try {
                    val channel = client.connection.datagramChannel()
                    // With no acknowledgement coming back the sender's congestion window fills, and then its send queue.
                    acks.store(Acks.Withheld)
                    var accepted = 0L
                    var refused = 0L
                    repeat(ATTEMPTS) {
                        try {
                            send(channel)
                            accepted++
                        } catch (full: QuicDatagramRefused) {
                            assertIs<DatagramRefusal.QueueFull>(full.refusal)
                            refused++
                        }
                    }
                    assertTrue(refused > 0, "the overrun must refuse some sends: $accepted accepted, $refused refused")
                    assertTrue(accepted > RECV_QUEUE, "the receiver must be sent more than its queue holds: $accepted accepted")
                    acks.store(Acks.Flowing)

                    val receiving = withTimeout(WAIT) { serverSide.await() }
                    val arrived = withTimeout(WAIT) { readStatsUntil(receiving) { it.datagramsReceived == accepted } }
                    assertEquals(
                        accepted,
                        arrived.datagramsReceived,
                        "the receiver's own count of arrivals is what the sender's sends were accepted",
                    )

                    val sent = withTimeout(WAIT) { readStatsUntil(client.connection) { it.datagramsSent == accepted } }
                    assertEquals(refused, sent.datagramDrops.refusedQueueFull, "refused at the sender, by the queue")
                    assertEquals(
                        ATTEMPTS.toLong(),
                        sent.datagramsSent + sent.datagramDrops.refusedQueueFull,
                        "the connection's own sent + refused = attempts",
                    )

                    everythingArrived.complete(Unit)
                    val kept = withTimeout(WAIT) { delivered.await() }
                    val taken = assertIs<QuicStatsRead.Read>(receiving.stats()).stats
                    val dropped = taken.datagramDrops.receiveQueue
                    assertTrue(dropped > 0, "a slow receiver drops: delivered $kept")
                    assertEquals(taken.datagramsReceived, kept + dropped, "received = delivered + dropped")
                } finally {
                    client.connection.close(QuicError.NoError)
                }
            }
        }

    private suspend fun readStatsUntil(
        connection: CoreConnection,
        done: (QuicConnectionStats) -> Boolean,
    ): QuicConnectionStats {
        while (true) {
            val stats = assertIs<QuicStatsRead.Read>(connection.stats()).stats
            if (done(stats)) return stats
            delay(SETTLE)
        }
    }

    private suspend fun send(channel: CoreDatagramChannel) {
        val buffer = BufferPool.io.allocate(PAYLOAD.bytes)
        repeat(PAYLOAD) { buffer.writeByte(it.toByte()) }
        buffer.resetForRead()
        try {
            channel.sendRaising(buffer)
        } finally {
            buffer.freeIfNeeded()
        }
    }

    private companion object {
        const val PAYLOAD = 1000
        const val ATTEMPTS = 300
        const val SEND_QUEUE = 8
        const val RECV_QUEUE = 3
        val QUIET = 500.milliseconds
        val WAIT = 20.seconds
        val SETTLE = 20.milliseconds
    }
}
