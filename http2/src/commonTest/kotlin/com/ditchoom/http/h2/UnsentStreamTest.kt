package com.ditchoom.http.h2

import com.ditchoom.http.Method
import com.ditchoom.outcome.End
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * A stream has its id from the moment its request is taken, but for the server it is idle until the first octet of its HEADERS is
 * written (RFC 9113 section 5.1): any frame but HEADERS and PRIORITY of a server on an idle stream is a connection error of
 * PROTOCOL_ERROR, and HEADERS of a server on one is too (section 5.1.1: the server opens even streams only).
 */
class UnsentStreamTest {
    private val get = request(Method.Get, "/", "host" to "h")

    /** Every frame a server may name a stream with, on stream [id]. */
    private fun frames(id: Int): List<Pair<String, ByteArray>> =
        listOf(
            "HEADERS" to headers(id, END_STREAM, status200),
            "DATA" to data(id, "x"),
            "RST_STREAM" to frame(RST_STREAM, 0, id, int32(H2Code.Cancel.wire)),
            "WINDOW_UPDATE" to frame(WINDOW_UPDATE, 0, id, int32(1)),
        )

    @Test
    fun aFrameOnARequestWhoseHeadNeverLeftIsAConnectionError() {
        for ((name, bytes) in frames(1)) {
            val rig = Rig()
            rig.frames()
            // Taken by the machine, not yet written: the server's frame is read in the turn before the flush that writes the head.
            val (_, events) = rig.open(get)
            rig.h.feed(buffer(bytes))
            assertEquals(0, events.finalStatus, "$name: no response was heard")
            assertEquals(H2Violation.Frame.IdleStream, assertIs<End.Violated>(events.end, name), name)
            val wrote = parseFrames(rig.h.writtenBytes())
            assertEquals(H2Code.ProtocolError.wire, rig.goAwayCode(wrote), "$name: $wrote")
            assertTrue(wrote.none { it.stream == 1 }, "$name: nothing names a stream the server never saw: $wrote")
        }
    }

    @Test
    fun aFrameOnAStreamAboveTheLastOneWrittenIsAConnectionErrorWhileALowerOneRuns() {
        for ((name, bytes) in frames(3)) {
            val rig = Rig()
            rig.open(get, name = "a")
            rig.frames()
            val (_, second) = rig.open(get, name = "b")
            rig.h.feed(buffer(bytes))
            assertIs<H2Violation.Frame.IdleStream>(second.end, name)
        }
    }

    @Test
    fun aFrameOnACancelledRequestThatNeverLeftIsAConnectionErrorToo() {
        val rig = Rig()
        rig.frames()
        val (stream, _) = rig.open(get)
        rig.client.cancel(stream)
        rig.feed(headers(1, END_STREAM, status200))
        assertEquals(H2Code.ProtocolError.wire, rig.goAwayCode(rig.frames()))
    }

    @Test
    fun aHeadThatIsEncodedButHasNoRoomLeavesItsStreamIdle() {
        val rig = Rig()
        rig.frames()
        rig.h.room(64) // enough to encode the block, too little for its first piece
        val (_, events) = rig.open(request(Method.Get, "/", "host" to "h", "x-big" to "\u007e".repeat(4_000)))
        rig.h.flush()
        assertTrue(parseFrames(rig.h.writtenBytes()).none { it.type == HEADERS }, "no piece of the head is out")
        rig.h.feed(buffer(headers(1, END_STREAM, status200)))
        assertIs<H2Violation.Frame.IdleStream>(events.end)
    }

    @Test
    fun aStreamIsNoLongerIdleOnceTheFirstPieceOfItsHeadIsOut() {
        val rig = Rig()
        rig.frames()
        val (_, events) = rig.open(request(Method.Get, "/", "host" to "h", "x-big" to "\u007e".repeat(40_000)))
        rig.h.room(2 * 1024)
        val begun = parseFrames(rig.h.writtenBytes())
        assertTrue(begun.any { it.type == HEADERS } && begun.none { it.flags and END_HEADERS != 0 }, "the block is half written: $begun")
        rig.h.feed(buffer(frame(RST_STREAM, 0, 1, int32(H2Code.EnhanceYourCalm.wire))))
        assertEquals(H2Code.EnhanceYourCalm, assertIs<End.PeerReset>(events.end).code)
    }
}
