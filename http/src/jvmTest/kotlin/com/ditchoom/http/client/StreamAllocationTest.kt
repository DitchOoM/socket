package com.ditchoom.http.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.toReadBuffer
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
import com.ditchoom.io.readEach
import com.ditchoom.outcome.End
import com.ditchoom.sansio.FieldName
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.call.ReplaySafety
import com.ditchoom.sansio.testkit.MachineHarness
import com.ditchoom.sansio.testkit.VirtualClock
import com.ditchoom.sansio.testkit.VirtualTransport
import com.ditchoom.testshared.AllocationWindows
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import java.lang.management.ManagementFactory
import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * What one piece of a streamed body allocates once warm, on one thread, from the connection's read to the handler's
 * return and the piece's release: HTTP/1.1 through [Exchange.readLent] on a pooled connection, and HTTP/2's machine
 * into a [LentContent] with the credit going back on release. The caller has no dispatcher, so the lane resumes it in
 * place: each piece is one wake, one handler call, one release, one wait. Each round is measured alone and the smallest
 * is gated (a JIT compile request charges one round, a per-piece allocation every round). `jvmAllocationC1Test` runs it
 * again with -XX:TieredStopAtLevel=1, so the gate cannot pass only through C2's escape analysis.
 */
class StreamAllocationTest {
    private var sink = 0L
    private var ended = 0
    private val completion =
        object : Continuation<Any?> {
            override val context: CoroutineContext get() = EmptyCoroutineContext

            override fun resumeWith(result: Result<Any?>) {
                result.getOrThrow()
                ended++
            }
        }
    private val piece = BufferFactory.managed().allocate(PIECE.bytes).also { it.position(PIECE) }

    private val net = VirtualTransport(VirtualClock())
    private val http =
        httpForTest(
            net,
            com.ditchoom.http.Origin
                .Http("example.test"),
            BufferFactory.managed(),
            HttpSettings.Default.withDispatcher(Dispatchers.Unconfined),
        )

    @AfterTest
    fun close() = runBlocking { http.endNow() }

    private inline fun perPiece(feedOne: () -> Unit): LongArray {
        repeat(WARM_UP * PER_ROUND) { feedOne() }
        return AllocationWindows
            .roundsOn(longArrayOf(Thread.currentThread().id), ROUNDS) { repeat(PER_ROUND) { feedOne() } }
            .all(0)
            .map { it / PER_ROUND }
            .toLongArray()
    }

    @Test
    fun anHttp1StreamedPieceAllocatesNothing() {
        val route = Route(Method.Get, ReplaySafety.Safe)
        val call: suspend () -> Any? = {
            val ex = http.begin(route)
            ex.path("/export")
            BuiltRequest(ex).readLent {
                body
                    .readEach {
                        sink += remaining
                        skip()
                    }.let { }
            }
        }
        call.startCoroutine(completion)
        val link = net.open()
        link.feed("HTTP/1.1 200 OK\r\ncontent-length: ${Long.MAX_VALUE / 2}\r\n\r\n".toReadBuffer())
        val h1 =
            perPiece {
                piece.position(0)
                link.feed(piece)
            }
        val bytes = sink
        assertEquals((WARM_UP + ROUNDS) * PER_ROUND.toLong() * PIECE, bytes, "every piece reached the handler")
        assertEquals(0, link.keptOutstanding, "and was released")
        report("HTTP/1.1 Exchange.readLent", h1)
    }

    @Test
    fun anHttp2StreamedPieceAllocatesNothing() {
        val client =
            H2Client(
                H2Settings.Default.withStreamWindow((1 shl 20).bytes).withConnectionWindow((1 shl 20).bytes),
                Scheme.Http,
                BufferFactory.managed(),
            )
        val h = MachineHarness(client, VirtualClock(), 1 shl 20, 1 shl 20)
        h.room(1 shl 20)
        h.feed(wire(frameHead(0, 0x4, 0, 0) + frameHead(0, 0x4, 0x1, 0)))
        val body = LentContent(BufferFactory.managed(), VirtualClock())
        val fields = FieldList(BufferFactory.managed())
        fields.add(FieldName("host"), "h")
        client
            .send(
                RequestHead(Method.Get, RequestTarget("/"), HttpVersion.Http2, fields),
                MessageContent.None,
                object : ResponseEvents<ReceivedHead> {
                    override fun head(response: ReceivedHead) = Unit

                    override fun piece(content: ByteSegments) = body.deliver(content)

                    override fun ended(
                        end: End,
                        trailers: Fields,
                    ) = body.ended(end)
                },
            ).fold({ it }, { error("busy") }, { error("closed") })
        val consume: suspend () -> Any? = {
            body.readEach {
                sink += remaining
                skip()
            }
        }
        consume.startCoroutine(completion)
        h.flush().let { } // the request goes out, and is answered
        h.feed(wire(frameHead(1, 0x1, 0x4, 1) + byteArrayOf(0x88.toByte())))
        val frame = BufferFactory.managed().allocate((9 + PIECE).bytes)
        for (b in frameHead(PIECE, 0x0, 0, 1)) frame.writeByte(b)
        frame.position(9 + PIECE)
        val h2 =
            perPiece {
                frame.position(0)
                h.feed(frame)
                h.discardOutput()
            }
        assertEquals((WARM_UP + ROUNDS) * PER_ROUND.toLong() * PIECE, sink, "every piece reached the handler")
        assertEquals(0, h.keptOutstanding, "and was released, its credit back")
        report("HTTP/2 machine into LentContent", h2)
    }

    private fun report(
        what: String,
        rounds: LongArray,
    ) {
        val c1 = "-XX:TieredStopAtLevel=1" in ManagementFactory.getRuntimeMXBean().inputArguments
        val best = rounds.min()
        println(
            "ALLOC per streamed piece (${if (c1) "C1" else "C2"}, min of $ROUNDS rounds of $PER_ROUND): $what=$best B (rounds ${rounds.toList()})",
        )
        assertTrue(best == 0L, "$what: $best B per piece")
    }

    private fun frameHead(
        length: Int,
        type: Int,
        flags: Int,
        stream: Int,
    ): ByteArray =
        byteArrayOf(
            (length ushr 16).toByte(),
            (length ushr 8).toByte(),
            length.toByte(),
            type.toByte(),
            flags.toByte(),
            (stream ushr 24).toByte(),
            (stream ushr 16).toByte(),
            (stream ushr 8).toByte(),
            stream.toByte(),
        )

    private fun wire(b: ByteArray): ReadBuffer {
        val buf = BufferFactory.managed().allocate(b.size.bytes)
        for (x in b) buf.writeByte(x)
        buf.resetForRead()
        return buf
    }

    private companion object {
        const val PIECE = 1024
        const val WARM_UP = 20
        const val ROUNDS = 8
        const val PER_ROUND = 2_000
    }
}
