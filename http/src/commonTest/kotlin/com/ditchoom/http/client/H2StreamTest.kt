package com.ditchoom.http.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.http.FieldList
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.MessageContent
import com.ditchoom.http.Method
import com.ditchoom.http.ReceivedHead
import com.ditchoom.http.RequestHead
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.ResponseEvents
import com.ditchoom.http.Scheme
import com.ditchoom.http.h2.H2Client
import com.ditchoom.http.h2.H2Settings
import com.ditchoom.http.h2.H2Stream
import com.ditchoom.outcome.End
import com.ditchoom.sansio.FieldName
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.testkit.MachineHarness
import com.ditchoom.sansio.testkit.VirtualClock
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * A streamed body on HTTP/2's machine, as an HTTP/2 pool will wire it: the stream's events feed a [LentContent] the
 * caller's block reads. The stream's flow-control credit returns as the handler releases each piece, so a slow
 * handler holds its stream at its window, and only its stream (RFC 9113 §5.2).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class H2StreamTest {
    private class Boom : RuntimeException()

    /** What an HTTP/2 exchange hands a streamed call: its pieces and its end. */
    private class Streamed(
        val body: LentContent,
    ) : ResponseEvents<ReceivedHead> {
        override fun head(response: ReceivedHead) = Unit

        override fun piece(content: ByteSegments) = body.deliver(content)

        override fun ended(
            end: End,
            trailers: Fields,
        ) = body.ended(end)
    }

    /** Releases every piece at once, counting its bytes. */
    private class Draining : ResponseEvents<ReceivedHead> {
        var bytes = 0

        override fun head(response: ReceivedHead) = Unit

        override fun piece(content: ByteSegments) {
            bytes += content.size.inWholeBytes.toInt()
            content.close()
        }

        override fun ended(
            end: End,
            trailers: Fields,
        ) = Unit
    }

    private class Rig {
        val clock = VirtualClock()
        val client =
            H2Client(
                H2Settings.Default
                    .withStreamWindow(20_000.bytes)
                    .withConnectionWindow(65_535.bytes),
                Scheme.Http,
                BufferFactory.managed(),
            )
        val h = MachineHarness(client, clock, 1 shl 20, 1 shl 20)

        init {
            h.room(1 shl 20)
            feed(frame(SETTINGS, 0, 0) + frame(SETTINGS, ACK, 0))
        }

        // The server answers what it read: the requests go out first.
        fun feed(b: ByteArray) {
            h.flush().let { }
            h.feed(buffer(b))
        }

        fun open(events: ResponseEvents<ReceivedHead>): H2Stream {
            val f = FieldList(BufferFactory.managed())
            f.add(FieldName("host"), "h")
            val head = RequestHead(Method.Get, RequestTarget("/"), HttpVersion.Http2, f)
            return client.send(head, MessageContent.None, events).fold({ it }, { error("busy") }, { error("closed") })
        }

        /** The WINDOW_UPDATE increments written for [stream] since the last call. */
        fun updates(stream: Int): List<Long> {
            h.flush()
            val out = h.writtenBytes()
            val b = ByteArray(out.remaining()) { out.readByte() }
            var at = if (b.size >= PREFACE.length && b.copyOfRange(0, PREFACE.length).decodeToString() == PREFACE) PREFACE.length else 0
            val found = ArrayList<Long>()
            while (at + 9 <= b.size) {
                val n = ((b[at].toInt() and 0xFF) shl 16) or ((b[at + 1].toInt() and 0xFF) shl 8) or (b[at + 2].toInt() and 0xFF)
                val id =
                    ((b[at + 5].toInt() and 0x7F) shl 24) or ((b[at + 6].toInt() and 0xFF) shl 16) or
                        ((b[at + 7].toInt() and 0xFF) shl 8) or (b[at + 8].toInt() and 0xFF)
                if (b[at + 3].toInt() == WINDOW_UPDATE && id == stream) {
                    var v = 0L
                    for (k in 0 until 4) v = (v shl 8) or (b[at + 9 + k].toLong() and 0xFF)
                    found.add(v)
                }
                at += 9 + n
            }
            return found
        }
    }

    @Test
    fun aSlowHandlerHoldsItsStreamsCreditUntilItReturnsWhileAnotherStreamFlows() =
        runTest {
            val rig = Rig()
            val body = LentContent(BufferFactory.managed(), rig.clock)
            rig.open(Streamed(body))
            val other = Draining()
            rig.open(other)
            rig.feed(headers(1) + headers(3))
            rig.updates(0)
            val seen = ArrayList<Int>()
            // The handler suspends for a second of virtual time per piece: the test's clock moves only when it says so.
            val consumer =
                async {
                    body.pieces { chunk ->
                        seen.add(chunk.remaining)
                        chunk.skip()
                        delay(SECOND_MS)
                    }
                }
            runCurrent()
            rig.feed(data(1, 10_000) + data(1, 10_000))
            runCurrent()
            assertEquals(listOf(10_000), seen, "the handler is on the first piece; the second waits")
            assertEquals(emptyList(), rig.updates(1), "no credit for stream 1 while its handler holds its pieces")

            rig.feed(data(3, 10_000) + data(3, 10_000))
            assertEquals(listOf(20_000L), rig.updates(3), "stream 3 is credited as it releases")
            assertEquals(20_000, other.bytes)

            advanceTimeBy(SECOND_MS)
            runCurrent()
            assertEquals(listOf(10_000L), rig.updates(1), "the first piece's credit returns when its handler returned")
            assertEquals(listOf(10_000, 10_000), seen)
            advanceTimeBy(SECOND_MS)
            runCurrent()
            assertEquals(listOf(10_000L), rig.updates(1), "and the second's when its handler returned")

            rig.feed(data(1, 0, END_STREAM))
            runCurrent()
            assertIs<End.PeerFinished>(consumer.await())
            assertEquals(0, rig.h.keptOutstanding)
        }

    @Test
    fun aThrowingHandlerReleasesItsPieceAndEveryQueuedOneAndTheStreamEndsTyped() =
        runTest {
            val rig = Rig()
            val body = LentContent(BufferFactory.managed(), rig.clock)
            val stream = rig.open(Streamed(body))
            rig.feed(headers(1))
            val boom = Boom()
            val consumer =
                async {
                    // swallowed-cause-ok: what it threw is what is asserted
                    runCatching { body.pieces { throw boom } }
                }
            rig.feed(data(1, 10_000) + data(1, 5_000))
            runCurrent()
            assertSame(boom, consumer.await().exceptionOrNull())
            assertEquals(0, rig.h.keptOutstanding, "the piece it threw on and the one behind it are released")
            assertEquals(listOf(15_000L), rig.updates(1), "and their credit is back")
            // What the exchange does next: the stream is cancelled, and its events end with our reset.
            rig.client.cancel(stream)
            rig.updates(1)
            assertTrue(body.isOver)
            rig.feed(data(1, 1_000))
            assertEquals(0, rig.h.keptOutstanding, "a piece that arrives after the caller left is released by the lane")
        }

    @Test
    fun aCallerCancelledMidBodyReleasesEveryPiece() =
        runTest {
            val rig = Rig()
            val body = LentContent(BufferFactory.managed(), rig.clock)
            rig.open(Streamed(body))
            rig.feed(headers(1))
            val consumer = async { body.pieces { awaitCancellation() } }
            rig.feed(data(1, 5_000) + data(1, 5_000) + data(1, 5_000))
            runCurrent()
            assertEquals(3, rig.h.keptOutstanding)
            assertEquals(emptyList(), rig.updates(1))
            consumer.cancel()
            runCurrent()
            assertEquals(0, rig.h.keptOutstanding, "the piece in the handler and the two queued are released")
            // Half the window (10 000) released goes out at once; the last 5 000 waits for the usual half window.
            assertEquals(listOf(10_000L), rig.updates(1))
        }

    private companion object {
        const val SECOND_MS = 1_000L
        const val DATA = 0x0
        const val HEADERS = 0x1
        const val SETTINGS = 0x4
        const val WINDOW_UPDATE = 0x8
        const val ACK = 0x1
        const val END_STREAM = 0x1
        const val END_HEADERS = 0x4
        const val PREFACE = "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n"

        fun frame(
            type: Int,
            flags: Int,
            stream: Int,
            payload: ByteArray = ByteArray(0),
        ): ByteArray {
            val n = payload.size
            val head =
                byteArrayOf(
                    (n ushr 16).toByte(),
                    (n ushr 8).toByte(),
                    n.toByte(),
                    type.toByte(),
                    flags.toByte(),
                    (stream ushr 24).toByte(),
                    (stream ushr 16).toByte(),
                    (stream ushr 8).toByte(),
                    stream.toByte(),
                )
            return head + payload
        }

        /** HEADERS with `:status: 200` (static index 8). */
        fun headers(stream: Int): ByteArray = frame(HEADERS, END_HEADERS, stream, byteArrayOf(0x88.toByte()))

        fun data(
            stream: Int,
            n: Int,
            flags: Int = 0,
        ): ByteArray = frame(DATA, flags, stream, ByteArray(n) { 'x'.code.toByte() })

        fun buffer(b: ByteArray): ReadBuffer {
            val buf = BufferFactory.managed().allocate((maxOf(1, b.size)).bytes)
            for (x in b) buf.writeByte(x)
            buf.resetForRead()
            return buf
        }
    }
}
