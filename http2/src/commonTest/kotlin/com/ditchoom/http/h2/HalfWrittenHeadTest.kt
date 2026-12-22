package com.ditchoom.http.h2

import com.ditchoom.http.Method
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * A header block half on the wire (RFC 9113 §6.10: only CONTINUATION of that stream may follow) on virtual time, with the room of each
 * flush set by the test. What ends the connection while it is half written, how long a peer that stops reading may hold it so, and how
 * small the pieces of it may get.
 */
class HalfWrittenHeadTest {
    private fun big(
        n: Int,
        seed: Int = 7,
    ): String {
        var x = seed
        return CharArray(n) {
            x = x * 1_103_515_245 + 12_345
            ('!'.code + ((x ushr 16) and 0x7FFF) % 90).toChar()
        }.concatToString()
    }

    private fun halfWritten(): Rig {
        val rig = Rig()
        rig.frames()
        rig.open(request(Method.Get, "/a", "host" to "h", "x-big" to big(40_000)), name = "a")
        rig.h.room(2 * 1024)
        val frames = parseFrames(rig.h.writtenBytes())
        assertTrue(frames.isNotEmpty() && frames.none { it.flags and END_HEADERS != 0 }, "the block is half written: $frames")
        return rig
    }

    // RFC 9113 §6.10: after a HEADERS without END_HEADERS "a receiver MUST treat the receipt of any other type of frame ... as a connection
    // error of type PROTOCOL_ERROR". A GOAWAY between the pieces would make the peer fail with PROTOCOL_ERROR and lose the reason, so with
    // room the block is finished first and the GOAWAY follows it (§5.4.1 allows the connection error to be signalled after).
    @Test
    fun aConnectionFailingWithAHeadHalfWrittenFinishesTheBlockBeforeItsGoAway() {
        val rig = halfWritten()
        rig.feed(frame(DATA, 0, 0, ByteArray(1))) // DATA on stream 0: PROTOCOL_ERROR, owed as a GOAWAY
        rig.h.room(1 shl 20)
        val frames = parseFrames(rig.h.writtenBytes())
        val goAway = frames.indexOfFirst { it.type == GOAWAY }
        assertTrue(goAway > 0, "$frames")
        val ended = frames.indexOfFirst { it.flags and END_HEADERS != 0 }
        assertTrue(ended in 0 until goAway, "END_HEADERS ($ended) comes before the GOAWAY ($goAway): $frames")
        assertTrue(
            frames.take(goAway).all { it.type == CONTINUATION || it.type == HEADERS },
            "only the block's own frames before it: $frames",
        )
        assertEquals(H2Code.ProtocolError.wire, frames[goAway].int(4))
    }

    // With no room the block cannot be finished, so no GOAWAY goes out between its pieces: the link is cut after the stall wait instead.
    @Test
    fun aFailingConnectionWhoseHeadCannotBeFinishedIsCutWithoutAGoAwayAfterTheStallWait() {
        val rig = halfWritten()
        rig.feed(frame(DATA, 0, 0, ByteArray(1)))
        val wait = H2AbuseLimits.Default.windowStallWait
        rig.h.advance((wait - 1.seconds).inWholeNanoseconds)
        assertTrue(!rig.h.isEnded, "still within the wait (its input is refused, the link is not cut)")
        rig.h.advance(2.seconds.inWholeNanoseconds)
        assertTrue(rig.h.isEnded, "the wait passed: the link is cut")
        assertTrue(parseFrames(rig.h.writtenBytes()).none { it.type == GOAWAY }, "no GOAWAY inside the block")
    }

    // A peer that stops reading in the middle of a head: no control frame can go out meanwhile, so the wait for it is bounded by the same
    // rule as a hold (H2AbuseLimits.windowStallWait), not by keep-alive.
    @Test
    fun aPeerThatStopsReadingInTheMiddleOfAHeadEndsTheConnectionAtTheStallWait() {
        val rig = halfWritten()
        val wait = H2AbuseLimits.Default.windowStallWait
        rig.h.advance((wait - 1.seconds).inWholeNanoseconds)
        assertTrue(!rig.h.hasRefused && !rig.h.isEnded, "still within the wait")
        rig.h.advance(2.seconds.inWholeNanoseconds)
        assertTrue(rig.h.hasRefused || rig.h.isEnded, "the wait passed with the head half written: the connection ends")
        assertEquals(H2Code.EnhanceYourCalm, rig.client.link.failCode)
    }

    @Test
    fun aPeerThatReadsAgainResetsTheHeadsWait() {
        val rig = halfWritten()
        val wait = H2AbuseLimits.Default.windowStallWait
        rig.h.advance((wait - 1.seconds).inWholeNanoseconds)
        rig.h.room(2 * 1024) // some of the block goes out: the peer reads
        rig.h.advance((wait - 1.seconds).inWholeNanoseconds)
        assertTrue(!rig.h.hasRefused && !rig.h.isEnded, "the wait began again with the progress")
    }

    @Test
    fun aHeadWrittenInTricklesOfRoomIsNeverInPiecesSmallerThanTheLeastFragment() {
        val rig = halfWritten()
        val pieces = ArrayList<Frame>()
        for (room in listOf(10, 11, 20, 100, 264)) {
            rig.h.room(room)
            pieces.addAll(parseFrames(rig.h.writtenBytes()))
        }
        assertTrue(pieces.none { it.payload.size < 256 }, "pieces of ${pieces.map { it.payload.size }}")
        rig.h.room(1 shl 20)
        val rest = parseFrames(rig.h.writtenBytes())
        assertTrue(rest.any { it.flags and END_HEADERS != 0 }, "the head ends once there is room: $rest")
    }
}
