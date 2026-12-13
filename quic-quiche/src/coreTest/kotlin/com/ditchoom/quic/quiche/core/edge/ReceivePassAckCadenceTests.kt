package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.writeBytes
import com.ditchoom.io.writeFully
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.network
import com.ditchoom.quic.quiche.core.demux.withCoreStreamServer
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.loop.MAX_PER_PASS
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.core.udp.DatagramBatchIo
import com.ditchoom.quic.quiche.core.udp.ReceiveBatch
import com.ditchoom.quic.quiche.core.udp.ReceiveBatchResult
import com.ditchoom.quic.quiche.core.udp.SendBatch
import com.ditchoom.quic.quiche.core.udp.SendBatchResult
import com.ditchoom.testkit.flight.recordedBlocking
import kotlinx.coroutines.awaitCancellation
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * A sender is ACK-clocked, so how long a receiver reads before it acknowledges is the sender's round time. The loop read a
 * socket for up to 512 datagrams a pass, and a burst that arrived while it read (a 2.5 GbE sender into a loop that reads
 * at the wire's pace) kept the pass going to that bound: one ACK for 300 datagrams, 2 to 5 ms after the burst, which cut a
 * Linux client's upload to a macOS server to a fifth of the other way round (50 against 250 MiB/s, no loss, no timeout).
 * A pass reads at most [MAX_PER_PASS] datagrams before it sends, and that is at most two batches.
 */
@OptIn(ExperimentalAtomicApi::class)
class ReceivePassAckCadenceTests {
    private val loops = LoopSet(1, stack = testNetStack)

    @AfterTest
    fun closeLoops() = loops.close()

    /** The most datagrams the loop took in between two of its sends. Loop thread writes, the test reads after the connection is idle. */
    private class Spacing(
        private val real: DatagramBatchIo,
    ) : DatagramBatchIo by real {
        private val since = AtomicInt(0)
        val longest = AtomicInt(0)

        override fun receive(into: ReceiveBatch): ReceiveBatchResult {
            val got = real.receive(into)
            val total = since.fetchAndAdd(into.count) + into.count
            if (total > longest.load()) longest.store(total)
            return got
        }

        override fun send(batch: SendBatch): SendBatchResult {
            since.store(0)
            return real.send(batch)
        }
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
                wrapIo = { io -> Spacing(io).also { servers.add(it) } },
                onStream = { awaitCancellation() },
            ) { server ->
                val client = connectCore(server.port, loops = loops)
                try {
                    val chunk = ByteArray(STREAM_BYTES) { (it % 251).toByte() }
                    repeat(STREAMS) {
                        client.connection.openStream().writeFully(
                            BufferFactory.network().allocate(chunk.size.bytes).apply {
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
                val longest = servers.maxOf { it.longest.load() }
                assertTrue(longest > 0, "the server received nothing")
                assertTrue(
                    longest <= MAX_PER_PASS,
                    "the server took $longest datagrams between two of its sends; a pass is bounded at $MAX_PER_PASS",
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
