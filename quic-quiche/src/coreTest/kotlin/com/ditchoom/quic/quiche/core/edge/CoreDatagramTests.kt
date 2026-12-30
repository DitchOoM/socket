@file:OptIn(ExperimentalDatagramApi::class, ExperimentalAtomicApi::class, InternalDatagramLoopApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.writeBytes
import com.ditchoom.quic.DatagramOptions
import com.ditchoom.quic.DatagramQueueLength
import com.ditchoom.quic.DatagramSupport
import com.ditchoom.quic.QuicCloseException
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicStatsRead
import com.ditchoom.quic.forServer
import com.ditchoom.quic.quiche.DatagramRefusal
import com.ditchoom.quic.quiche.QuicDatagramRefused
import com.ditchoom.quic.quiche.QuicDatagramTooLarge
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.sched.SendRule
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.core.udp.EndpointLinks
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testkit.udp.CopiedReceive
import com.ditchoom.testkit.udp.receiveCopied
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.udp.InternalDatagramLoopApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.LoopbackSocket)

/**
 * RFC 9221 datagrams on the core over a real loopback socket, on every platform: echoed in both directions, a send
 * refused with a typed reason, and a receive queue that is bounded and counts what it drops.
 */
class CoreDatagramTests {
    private val loops = LoopSet(1, clock = realClock, stack = testNetStack)
    private val inPlace = LoopSet(1, clock = realClock, sends = SendRule.InPlace, stack = testNetStack)
    private val on = coreTestOptions.withDatagrams(DatagramSupport.Enabled())

    @AfterTest
    fun closeLoops() {
        loops.close()
        inPlace.close()
    }

    @Test
    fun aConnectionWithDatagramsOnClosesCleanlyWithNoneSent() =
        recordedBlocking {
            withCoreServer(realClock, options = on.forServer(), onConnection = { delay(HOLD) }) { server ->
                val client = connectCore(realClock, server.port, loops = loops, options = on)
                assertTrue(client.connection.datagramChannel().maxPayload > 0.bytes)
                client.connection.close(QuicError.NoError)
            }
        }

    @Test
    fun datagramsEchoInBothDirectionsByteExact() =
        recordedBlocking {
            withCoreServer(realClock, options = on.forServer(), onConnection = { connection ->
                val channel = connection.datagramChannel()
                send(channel, payloadOf(SERVER_FIRST, 0))
                echo(channel)
            }) { server ->
                val client = connectCore(realClock, server.port, loops = loops, options = on)
                try {
                    val channel = client.connection.datagramChannel()
                    assertTrue(channel.maxPayload > 0.bytes, "datagrams are negotiated")
                    assertContentEquals(payloadOf(SERVER_FIRST, 0), receive(channel), "the server's own datagram reaches the client")
                    for (n in 0 until ECHOES) {
                        val sent = payloadOf(1 + n * 11 % 1_000, n)
                        send(channel, sent)
                        assertContentEquals(sent, receive(channel), "echo $n")
                    }
                    send(channel, ByteArray(0))
                    assertEquals(0, receive(channel).size, "an empty datagram is a datagram")
                } finally {
                    client.connection.close(QuicError.NoError)
                }
            }
        }

    @Test
    fun aDatagramLargerThanThePathCarriesIsRefusedWithWhatFits() =
        recordedBlocking {
            withCoreServer(realClock, options = on.forServer(), onConnection = { echo(it.datagramChannel()) }) { server ->
                val client = connectCore(realClock, server.port, loops = loops, options = on)
                try {
                    val channel = client.connection.datagramChannel()
                    val max = channel.maxPayload.toIntOrThrow()
                    assertTrue(max > 0)
                    val refusal = assertFailsWith<QuicDatagramTooLarge> { send(channel, ByteArray(max + 1)) }
                    assertEquals(max + 1, refusal.size)
                    assertEquals(max, refusal.maxBytes)
                    assertFailsWith<IllegalArgumentException> { send(channel, ByteArray(max + 1)) }
                    val whole = payloadOf(max, 7)
                    send(channel, whole)
                    assertContentEquals(whole, receive(channel), "a datagram of exactly what fits goes through")
                } finally {
                    client.connection.close(QuicError.NoError)
                }
            }
        }

    @Test
    fun aPeerThatDoesNotAdvertiseDatagramsIsATypedNotNegotiated() =
        recordedBlocking {
            withCoreServer(realClock, onConnection = { delay(HOLD) }) { server ->
                val client = connectCore(realClock, server.port, loops = loops, options = on)
                try {
                    val channel = client.connection.datagramChannel()
                    assertEquals(0.bytes, channel.maxPayload, "no datagram can be sent to this peer")
                    val refusal = assertFailsWith<QuicDatagramRefused> { send(channel, ByteArray(4)) }
                    assertIs<DatagramRefusal.NotNegotiated>(refusal.refusal)
                    assertFailsWith<IllegalStateException> { send(channel, ByteArray(4)) }
                } finally {
                    client.connection.close(QuicError.NoError)
                }
            }
        }

    @Test
    fun aConnectionWithDatagramsOffRefusesBothDirectionsAsNotNegotiated() =
        recordedBlocking {
            withCoreServer(realClock, options = on.forServer(), onConnection = { delay(HOLD) }) { server ->
                val client = connectCore(realClock, server.port, loops = loops)
                try {
                    val channel = client.connection.datagramChannel()
                    assertEquals(0.bytes, channel.maxPayload)
                    assertIs<DatagramRefusal.NotNegotiated>(assertFailsWith<QuicDatagramRefused> { send(channel, ByteArray(4)) }.refusal)
                    // No datagram can ever arrive on this connection: a receive answers that the datagrams are closed.
                    assertIs<CopiedReceive.Closed>(channel.receiveCopied())
                } finally {
                    client.connection.close(QuicError.NoError)
                }
            }
        }

    @Test
    fun aReceiverThatStopsReadingKeepsTheNewestDatagramsAndCountsTheRest() =
        recordedBlocking {
            val small =
                on.withDatagrams(
                    DatagramSupport.Enabled(
                        DatagramOptions.Default
                            .withRecvQueueLen(
                                (DatagramQueueLength.of(QUEUE) as DatagramQueueLength.Made.Ok).length,
                            ).withSendQueueLen((DatagramQueueLength.of(SENT) as DatagramQueueLength.Made.Ok).length),
                    ),
                )
            withCoreServer(realClock, options = small.forServer(), onConnection = { connection ->
                val channel = connection.datagramChannel()
                send(channel, payloadOf(SERVER_FIRST, 0))
                // The client reads that one, then goes quiet; the server sends the flood once it is told to.
                receive(channel)
                for (n in 1..SENT) {
                    send(channel, payloadOf(SERVER_FIRST, n))
                    delay(PACE)
                }
                delay(HOLD)
            }) { server ->
                val client = connectCore(realClock, server.port, loops = loops, options = small)
                try {
                    val channel = client.connection.datagramChannel()
                    receive(channel)
                    send(channel, ByteArray(1))

                    suspend fun dropped() = assertIs<QuicStatsRead.Read>(client.connection.stats()).stats.datagramDrops.receiveQueue
                    withTimeout(WAIT) {
                        while (dropped() < SENT - QUEUE) delay(SETTLE)
                    }
                    assertEquals((SENT - QUEUE).toLong(), dropped(), "everything past the bound is counted")
                    val kept = (0 until QUEUE).map { receive(channel) }
                    assertEquals(
                        (SENT - QUEUE + 1..SENT).toList(),
                        kept.map { it[1].toInt() and 0xFF },
                        "the newest datagrams are kept, in order",
                    )
                    assertFailsWith<TimeoutCancellationException> { withTimeout(QUIET) { channel.receiveCopied() } }
                } finally {
                    client.connection.close(QuicError.NoError)
                }
            }
        }

    @Test
    fun aServerHandlerSendingWhileItsLoopIsBusyHasTheWholeSendQueue() =
        recordedBlocking {
            val small =
                on.withDatagrams(
                    DatagramSupport.Enabled(
                        DatagramOptions.Default.withSendQueueLen((DatagramQueueLength.of(SENT) as DatagramQueueLength.Made.Ok).length),
                    ),
                )
            val stall = AtomicReference<Stall>(Stall.Off)
            val go = CompletableDeferred<Unit>()
            val refused = CompletableDeferred<List<Int>>()
            // Callers serve in place on both ends, as on Linux and Android: the client's receive enters its connection.
            val stalling = { io: EndpointLinks -> StallingIo(io, stall) }
            val served = small.forServer()
            withCoreServer(realClock, options = served, wrapIo = stalling, sends = SendRule.InPlace, onConnection = { connection ->
                val channel = connection.datagramChannel()
                go.await()
                val notSent = ArrayList<Int>()
                try {
                    stall.store(Stall.Armed)
                    send(channel, payloadOf(SERVER_FIRST, 1))
                    stall.awaitHolding(WAIT)
                    // The server's loop is held in the write the first send woke, as a starved loop is: the rest queue.
                    for (n in 2..SENT) {
                        try {
                            send(channel, payloadOf(SERVER_FIRST, n))
                        } catch (full: QuicDatagramRefused) {
                            notSent += n
                        }
                    }
                } finally {
                    stall.store(Stall.Released)
                }
                refused.complete(notSent)
                delay(HOLD)
            }) { server ->
                val client = connectCore(realClock, server.port, loops = inPlace, options = small)
                try {
                    val channel = client.connection.datagramChannel()
                    go.complete(Unit)
                    assertEquals(emptyList(), withTimeout(WAIT) { refused.await() }, "no send of a send queue of $SENT was refused")
                    val got = (1..SENT).map { receive(channel)[1].toInt() and 0xFF }
                    // Each once, whole: the order they arrived in is the network's, not ours (UDP does not promise it).
                    assertEquals((1..SENT).toList(), got.sorted(), "every datagram arrives, once")
                } finally {
                    stall.store(Stall.Released)
                    client.connection.close(QuicError.NoError)
                }
            }
        }

    @Test
    fun aReceiveParkedWhenTheConnectionClosesEndsWithClosedAndNoLeak() =
        recordedBlocking {
            withCoreServer(realClock, options = on.forServer(), onConnection = { delay(HOLD) }) { server ->
                val client = connectCore(realClock, server.port, loops = loops, options = on)
                val channel = client.connection.datagramChannel()
                val parked = async { channel.receiveCopied() }
                delay(SETTLE)
                client.connection.close(QuicError.NoError)
                assertIs<CopiedReceive.Closed>(withTimeout(WAIT) { parked.await() })
                assertFailsWith<QuicCloseException> { send(channel, ByteArray(4)) }
            }
        }

    private suspend fun send(
        channel: CoreDatagramChannel,
        bytes: ByteArray,
    ) {
        val buffer: PlatformBuffer = BufferPool.io.allocate((maxOf(bytes.size, 1)).bytes)
        buffer.writeBytes(bytes)
        buffer.resetForRead()
        try {
            channel.sendRaising(buffer)
        } finally {
            buffer.freeIfNeeded()
        }
    }

    private suspend fun receive(channel: CoreDatagramChannel): ByteArray =
        withTimeout(WAIT) {
            val received = assertIs<CopiedReceive.Received>(channel.receiveCopied())
            val payload = received.datagram.payload
            val bytes = payload.readByteArray(payload.remaining())
            payload.freeIfNeeded()
            bytes
        }

    /** Echoes every datagram of [channel] back until the connection ends. */
    private suspend fun echo(channel: CoreDatagramChannel) {
        while (true) {
            when (val result = channel.receiveCopied()) {
                is CopiedReceive.Received -> {
                    val payload = result.datagram.payload
                    val bytes = payload.readByteArray(payload.remaining())
                    payload.freeIfNeeded()
                    send(channel, bytes)
                }
                is CopiedReceive.Closed -> return
            }
        }
    }

    private fun payloadOf(
        size: Int,
        seed: Int,
    ): ByteArray = ByteArray(size) { (it * 7 + seed).toByte() }.also { if (size > 1) it[1] = seed.toByte() }

    private companion object {
        const val SERVER_FIRST = 33
        const val ECHOES = 200
        const val QUEUE = 4
        const val SENT = 20
        val WAIT = 10.seconds
        val QUIET = 300.milliseconds
        val SETTLE = 20.milliseconds
        val PACE = 2.milliseconds
        val HOLD = 5.seconds
    }
}
