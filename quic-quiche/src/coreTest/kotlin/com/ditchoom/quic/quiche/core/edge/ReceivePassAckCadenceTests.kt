package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.writeBytes
import com.ditchoom.io.datagram.ReceiveResult
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.quiche.core.demux.withCoreStreamServer
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.loop.MAX_PER_PASS
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.core.udp.BatchSent
import com.ditchoom.quic.quiche.core.udp.EndpointLinks
import com.ditchoom.quic.quiche.core.udp.ReceiveBatch
import com.ditchoom.quic.quiche.core.udp.SendBatch
import com.ditchoom.quic.quiche.core.udp.SocketTicket
import com.ditchoom.testkit.flight.recordedBlocking
import kotlinx.coroutines.awaitCancellation
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.LoopbackSocket)

/**
 * A sender is ACK-clocked, so how long a receiver reads before it acknowledges is the sender's round time. The loop read a
 * socket for up to 512 datagrams a pass, and a burst that arrived while it read (a 2.5 GbE sender into a loop that reads
 * at the wire's pace) kept the pass going to that bound: one ACK for 300 datagrams, 2 to 5 ms after the burst, which cut a
 * Linux client's upload to a macOS server to a fifth of the other way round (50 against 250 MiB/s, no loss, no timeout).
 * A pass reads at most [MAX_PER_PASS] datagrams before it sends, and that is at most two batches. The check counts per
 * pass ([PassTally]), not between two sends: a pass whose datagrams owed no ACK sends nothing.
 */
@OptIn(ExperimentalAtomicApi::class)
class ReceivePassAckCadenceTests {
    private val loops = LoopSet(1, clock = realClock, stack = testNetStack)

    @AfterTest
    fun closeLoops() = loops.close()

    /**
     * What the loop read in each of its passes. The loop thread writes, and the test reads once the connection is idle.
     * [passes] names the loop's pass the receive belongs to; it is set as soon as the server exists, before any client connects.
     */
    private class Spacing(
        private val real: EndpointLinks,
    ) : EndpointLinks by real {
        val tally = PassTally()
        val passes = AtomicReference<() -> Long>({ 0L })

        override fun receive(
            ticket: SocketTicket,
            into: ReceiveBatch,
        ): ReceiveResult {
            val got = real.receive(ticket, into)
            tally.received(into.count, passes.load()())
            return got
        }

        override fun send(batch: SendBatch): BatchSent {
            tally.sent()
            return real.send(batch)
        }
    }

    /**
     * The sequence the loaded Studio produced (129 datagrams between two sends against a bound of 128): a pass reads one
     * ACK-only datagram that owes no ACK and sends nothing, a late pass reads two full batches and sends. Counted between sends it
     * is 129; counted by pass it is 128, which is the bound the loop keeps.
     */
    @Test
    fun aPassThatSentNothingDoesNotAddItsReadsToTheNextPassBound() {
        val tally = PassTally()
        tally.received(1, passNumber = 1)
        tally.received(64, passNumber = 2)
        tally.received(64, passNumber = 2)
        tally.sent()
        assertEquals(129, tally.longestBetweenSends)
        assertEquals(MAX_PER_PASS, tally.longestPass)
    }

    @Test
    fun aPassThatReadsPastTheBoundIsSeen() {
        val tally = PassTally()
        repeat(3) { tally.received(64, passNumber = 7) }
        assertEquals(192, tally.longestPass, "a pass of three batches exceeds the bound")
    }

    @Test
    fun aPassReadsAtMostTwoBatchesBeforeItSends() {
        assertTrue(MAX_PER_PASS <= 2 * MAX_BATCH, "a pass reads up to $MAX_PER_PASS datagrams before the ACK for them goes out")
    }

    /**
     * The server application never touches its connection after accepting the streams, so every datagram of the upload
     * is read, and acknowledged, by the loop alone. An echo server would not do: its application threads write in place,
     * a connection a caller is inside is not served by the loop, and the datagrams it reads meanwhile are copied for the
     * caller, whose pass writes their ACK when it leaves. Under CPU load that is any time later (up to 280 datagrams
     * between two sends of an echo server on a loaded 24-core Linux box), and says nothing about the pass bound.
     */
    @Test
    fun aBurstIsAcknowledgedWithinOnePassBound() =
        recordedBlocking {
            val servers = ArrayList<Spacing>()
            withCoreStreamServer(
                realClock,
                wrapIo = { io -> Spacing(io).also { servers.add(it) } },
                onStream = { awaitCancellation() },
            ) { server ->
                servers.forEach { spacing -> spacing.passes.store { server.loop.counts.passes } }
                val client = connectCore(realClock, server.port, loops = loops)
                try {
                    val chunk = ByteArray(STREAM_BYTES) { (it % 251).toByte() }
                    repeat(STREAMS) {
                        client.connection.openStream().writeFullyFreeing(
                            BufferPool.io.allocate(chunk.size.bytes).apply {
                                writeBytes(chunk)
                                resetForRead()
                            },
                            10.seconds,
                        )
                    }
                } finally {
                    // Graceful: it ends once the server acknowledged every byte, so every datagram was read before the check.
                    client.connection.close(QuicError.NoError)
                }
                val longest = servers.maxOf { it.tally.longestPass }
                assertTrue(longest > 0, "the server received nothing")
                assertTrue(
                    longest <= MAX_PER_PASS,
                    "the server read $longest datagrams in one pass; a pass is bounded at $MAX_PER_PASS",
                )
            }
        }

    private companion object {
        /** A stream's initial receive window: what the client may send on one before the server reads. */
        const val STREAM_BYTES = 1024 * 1024
        const val STREAMS = 8
        const val MAX_BATCH = 64
    }
}

/**
 * Counts what a loop reads, per pass. The bound the loop keeps is on a pass: a pass reads at most MAX_PER_PASS datagrams
 * before it serves its connections and sends. What lies between two sends is not a pass: a pass that read only a peer's
 * ACK-only datagram (39 bytes, nothing to acknowledge) sends nothing, and the next pass, however late it runs (a loaded
 * host: its socket queue is full by then), reads a full bound of its own, so the count between two sends reaches
 * MAX_PER_PASS plus the datagrams of the passes before it that sent nothing.
 */
@OptIn(ExperimentalAtomicApi::class)
internal class PassTally {
    private var pass = -1L
    private var inPass = 0
    private var sinceSend = 0
    private val inOnePass = AtomicInt(0)
    private val betweenSends = AtomicInt(0)

    /** Written on the loop thread, read once the connection is idle. */
    val longestPass: Int get() = inOnePass.load()
    val longestBetweenSends: Int get() = betweenSends.load()

    /** [count] datagrams were read in loop pass number [passNumber]. */
    fun received(
        count: Int,
        passNumber: Long,
    ) {
        if (passNumber != pass) {
            pass = passNumber
            inPass = 0
        }
        inPass += count
        sinceSend += count
        if (inPass > inOnePass.load()) inOnePass.store(inPass)
        if (sinceSend > betweenSends.load()) betweenSends.store(sinceSend)
    }

    fun sent() {
        sinceSend = 0
    }
}
