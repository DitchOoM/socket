package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.QuicError
import com.ditchoom.quic.quiche.core.demux.withCoreEchoServer
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.loop.MAX_PER_PASS
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.core.udp.DatagramBatchIo
import com.ditchoom.quic.quiche.core.udp.ReceiveBatch
import com.ditchoom.quic.quiche.core.udp.ReceiveBatchResult
import com.ditchoom.quic.quiche.core.udp.SendBatch
import com.ditchoom.quic.quiche.core.udp.SendBatchResult
import com.ditchoom.testkit.flight.recordedBlocking
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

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
        val log = LongArray(4096)
        val at = AtomicInt(0)
        val hold = IntArray(2048)
        var snapshot: String? = null
        var lastC = IntArray(16)
        private val t0 = kotlin.time.TimeSource.Monotonic.markNow()

        fun note(kind: Long, n: Int) {
            val i = at.fetchAndAdd(1)
            log[(i and 2047) * 2] = t0.elapsedNow().inWholeNanoseconds
            log[(i and 2047) * 2 + 1] = kind * 100000 + n
            val d = com.ditchoom.quic.quiche.core.conn.DebugPaced.c
            hold[(i and 2047)] = d[6] * 1000000 + d[0] * 1000 + d[4]
        }

        fun dump(): String =
            buildString {
                val end = at.load()
                for (i in maxOf(0, end - 40) until end) {
                    val v = log[(i and 2047) * 2 + 1]
                    append(log[(i and 2047) * 2] / 1000).append(if (v / 100000 == 1L) " R " else " S ").append(v % 100000).append(" serve/turn/flushed=").append(hold[i and 2047] / 1000000).append("/").append(hold[i and 2047] / 1000 % 1000).append("/").append(hold[i and 2047] % 1000).append(" ")
                    append("\n")
                }
            }

        override fun receive(into: ReceiveBatch): ReceiveBatchResult {
            val got = real.receive(into)
            note(1, into.count)
            val total = since.fetchAndAdd(into.count) + into.count
            if (total > longest.load()) longest.store(total)
            if (total > MAX_PER_PASS && snapshot == null) snapshot = dump() + "\nC since last send: " + com.ditchoom.quic.quiche.core.conn.DebugPaced.c.indices.joinToString(" ") { "c$it=" + (com.ditchoom.quic.quiche.core.conn.DebugPaced.c[it] - lastC[it]) }
            return got
        }

        override fun send(batch: SendBatch): SendBatchResult {
            note(2, batch.pending)
            since.store(0)
            lastC = com.ditchoom.quic.quiche.core.conn.DebugPaced.c.copyOf()
            return real.send(batch)
        }
    }

    @Test
    fun aPassReadsAtMostTwoBatchesBeforeItSends() {
        assertTrue(MAX_PER_PASS <= 2 * MAX_BATCH, "a pass reads up to $MAX_PER_PASS datagrams before the ACK for them goes out")
    }

    @Test
    fun diagRepeated() {
        repeat(30) { aBurstIsAcknowledgedWithinOnePassBound() }
    }

    @Test
    fun aBurstIsAcknowledgedWithinOnePassBound() =
        recordedBlocking {
            val servers = ArrayList<Spacing>()
            withCoreEchoServer(wrapIo = { io -> Spacing(io).also { servers.add(it) } }) { server ->
                val client = connectCore(server.port, loops = loops)
                try {
                    val payload = ByteArray(UPLOAD) { (it % 251).toByte() }
                    val echoed = echoOver(client.connection.openStream(), payload)
                    assertEquals(payload.size, echoed.size)
                    val longest = servers.maxOf { it.longest.load() }
                    assertTrue(longest > 0, "the server received nothing")
                    assertTrue(
                        longest <= MAX_PER_PASS,
                        "the server took $longest datagrams between two of its sends; a pass is bounded at $MAX_PER_PASS\n" + servers.joinToString("\n--\n") { it.snapshot ?: "none" },
                    )
                } finally {
                    client.connection.close(QuicError.NoError)
                }
            }
        }

    private companion object {
        const val UPLOAD = 8 * 1024 * 1024
        const val MAX_BATCH = 64
    }
}
