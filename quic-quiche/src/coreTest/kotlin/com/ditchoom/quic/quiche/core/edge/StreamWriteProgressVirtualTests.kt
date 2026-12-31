package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.Deadline
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.Gone
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.IncomingStreams
import com.ditchoom.quic.KeepAlivePolicy
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.StreamWrite
import com.ditchoom.quic.acceptEachStream
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.read
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.quic.tuning.FlowControl
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toDuration

/**
 * A write waits for its peer for a stated time since the last byte the peer let through, not for a stated time in all: one large write to a
 * slow reader that keeps taking a little goes on past that time, and ends a stated time after the reader stops. The wait is the write's
 * [Deadline.Within], re-armed with every room the stream's sender finds; the peer's window is 4 KiB, so each 4 KiB it reads opens room again.
 */
class StreamWriteProgressVirtualTests {
    private fun options() =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(ApplicationProtocol("test")))
            .withCertificateCheck(QuicCertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(10.minutes) as IdleTimeout.After.Made.Ok).timeout)
            .withKeepAlive((KeepAlivePolicy.Every.of(5.seconds) as KeepAlivePolicy.Every.Made.Ok).policy)
            .withPmtuDiscovery(PmtuDiscovery.Off)
            .withIncomingStreams(IncomingStreams.Accept())
            .withFlowControl(
                FlowControl.Default.withInitialMaxStreamDataBidiRemote(
                    WINDOW.bytes.inWholeBytes
                        .toLong()
                        .bytes,
                ),
            )

    private fun payload(size: Int): ReadBuffer {
        val out = BufferPool.io.allocate(size.bytes)
        out.position(size)
        out.resetForRead()
        return out
    }

    @Test
    fun aWriteToASlowReaderThatKeepsTakingGoesOnPastItsWaitAndFinishes() =
        VirtualPair.with(options()) { pair ->
            val server = pair.accept().public()
            val client = pair.client.connection.public()
            val arrived = CompletableDeferred<QuicStream>()
            val serving =
                launch { server.acceptEachStream { arrived.complete(this as QuicStream).also { CompletableDeferred<Unit>().await() } } }
            val stream = client.open().getOrElse { throw AssertionError("no stream: $it") }
            var result: StreamWrite? = null
            launch { result = stream.send.seam.writeAndFree(payload(TOTAL), SendEnd.Finish, Deadline.Within(60.seconds)) }
            // The client's first bytes open the stream on the server.
            pair.runUntil { arrived.isCompleted }
            val reader = arrived.await()
            val started = pair.now()
            var reads = 0
            val seen = ArrayList<String>()
            while (result == null) {
                pair.runFor(30.seconds)
                assertTrue(reads < MOST_READS, "the write did not finish in $MOST_READS reads")
                takeSome(pair, reader, seen)
                reads++
            }
            val took = (pair.now() - started).nanos
            assertIs<StreamWrite.Written>(result, "the write ended with $result after ${(pair.now() - started).nanos}; reads $seen")
            assertTrue(took > 5.minutes, "the write took $took: the 60 s wait did not run over a slow reader's many 30 s turns")
            serving.cancel()
        }

    @Test
    fun theSameWriteEndsAWaitAfterTheReaderStops() =
        VirtualPair.with(options()) { pair ->
            val server = pair.accept().public()
            val client = pair.client.connection.public()
            val arrived = CompletableDeferred<QuicStream>()
            val serving =
                launch { server.acceptEachStream { arrived.complete(this as QuicStream).also { CompletableDeferred<Unit>().await() } } }
            val stream = client.open().getOrElse { throw AssertionError("no stream: $it") }
            var result: StreamWrite? = null
            var endedAt = -1L
            launch {
                result = stream.send.seam.writeAndFree(payload(TOTAL), SendEnd.Finish, Deadline.Within(60.seconds))
                endedAt = pair.now()
            }
            pair.runUntil { arrived.isCompleted }
            val reader = arrived.await()
            var lastRead = pair.now()
            val seen = ArrayList<String>()
            repeat(STOPS_AFTER) {
                pair.runFor(30.seconds)
                takeSome(pair, reader, seen)
                lastRead = pair.now()
            }
            pair.runUntil(within = 5.minutes) { result != null }
            assertIs<Gone.DeadlinePassed>(result, "the write ended with $result")
            val silence = (endedAt - lastRead).nanos
            assertTrue(
                silence >= 60.seconds && silence <= 61.seconds,
                "the write ended $silence after the reader's last read, not 60 s; reads $seen",
            )
            serving.cancel()
        }

    /** A write with no limit (the default a stream's write has: `UntilClosed`) waits for a reader that comes an hour late, and finishes. */
    @Test
    fun aWriteWithNoLimitWaitsAnHourForItsReaderAndThenFinishes() =
        VirtualPair.with(options()) { pair ->
            val server = pair.accept().public()
            val client = pair.client.connection.public()
            val arrived = CompletableDeferred<QuicStream>()
            val serving =
                launch { server.acceptEachStream { arrived.complete(this as QuicStream).also { CompletableDeferred<Unit>().await() } } }
            val stream = client.open().getOrElse { throw AssertionError("no stream: $it") }
            var result: StreamWrite? = null
            launch { result = stream.send.seam.writeAndFree(payload(TOTAL), SendEnd.Finish, Deadline.UntilClosed) }
            pair.runUntil { arrived.isCompleted }
            val reader = arrived.await()
            pair.runFor(1.hours)
            assertEquals(null, result, "an hour on, the write still waits: it has no limit")
            val seen = ArrayList<String>()
            var turns = 0
            while (result == null) {
                pair.runFor(1.seconds)
                takeSome(pair, reader, seen)
                assertTrue(++turns < MOST_READS, "the write did not finish in $MOST_READS reads")
            }
            assertIs<StreamWrite.Written>(result, "the write ended with $result")
            serving.cancel()
        }

    /** A read with no limit (the default a stream's read has: `UntilClosed`) waits an hour for its bytes and gets them. */
    @Test
    fun aReadWithNoLimitWaitsAnHourForItsBytesAndThenGetsThem() =
        VirtualPair.with(options()) { pair ->
            val server = pair.accept().public()
            val client = pair.client.connection.public()
            val arrived = CompletableDeferred<QuicStream>()
            val serving =
                launch { server.acceptEachStream { arrived.complete(this as QuicStream).also { CompletableDeferred<Unit>().await() } } }
            val stream = client.open().getOrElse { throw AssertionError("no stream: $it") }
            var first: StreamWrite? = null
            launch { first = stream.send.seam.writeAndFree(payload(1), SendEnd.More) }
            pair.runUntil { arrived.isCompleted && first != null }
            val peer = arrived.await()
            var got: Any? = null
            launch { got = stream.receive.seam.read(Deadline.UntilClosed) { it.remaining() } }
            pair.runFor(1.hours)
            assertEquals(null, got, "an hour on, the read still waits: it has no limit")
            var late: StreamWrite? = null
            launch { late = peer.send.seam.writeAndFree(payload(1), SendEnd.More) }
            pair.runUntil { got != null }
            assertIs<StreamWrite.Written>(late)
            assertEquals("Data(1)", got.toString())
            serving.cancel()
        }

    /** The reader takes what has arrived, a little: the window the writer's bytes wait for opens by that much. A finished stream has nothing left to take. */
    private fun CoroutineScope.takeSome(
        pair: VirtualPair,
        reader: QuicStream,
        seen: MutableList<String>,
    ) {
        launch {
            val taken =
                runCatching {
                    reader.receive.seam
                        .read(Deadline.Within(1.seconds)) {
                            val n = it.remaining()
                            it.position(it.limit())
                            n
                        }.toString()
                }.getOrElse { "closed" }
            seen += "${pair.now() / 1_000_000}ms:$taken"
        }
    }

    private val Long.nanos get() = this.toDuration(kotlin.time.DurationUnit.NANOSECONDS)

    private companion object {
        const val WINDOW = 4_096
        const val TOTAL = 4_096 * 40
        const val STOPS_AFTER = 3
        const val MOST_READS = 400
    }
}
