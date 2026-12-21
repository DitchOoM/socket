package com.ditchoom.http.h2

import com.ditchoom.buffer.bytes
import com.ditchoom.http.Method
import com.ditchoom.outcome.End
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * RFC 9113 section 5.1, "closed": frames that were in flight when this side reset or cancelled a stream are ignored and their
 * flow control is still credited (never a connection failure); a frame the peer sends after its own end or reset is an error
 * of the stream (after its RST_STREAM, or while only its side ended) or of the connection (both sides ended).
 */
class ClosedStreamTest {
    private val big = "x".repeat(16_000)
    private val get = request(Method.Get, "/", "host" to "h")

    private fun Rig.alive(): Boolean {
        val probe = ByteArray(8) { 0x55 }
        feed(frame(PING, 0, 0, probe))
        val frames = frames()
        return goAwayCode(frames) < 0 &&
            frames.any { it.type == PING && it.flags and ACK != 0 && it.payload.contentEquals(probe) }
    }

    private fun connectionCredit(frames: List<Frame>): Long =
        frames.filter { it.type == WINDOW_UPDATE && it.stream == 0 }.sumOf { it.int(0) }

    @Test
    fun dataInFlightWhenThisSideCancelsIsIgnoredAndItsWindowCredited() {
        // The smallest connection window (65535): a credit is written once half of it is owed, so the accounting shows in WINDOW_UPDATEs.
        val rig = Rig(settings = H2Settings.Default.withConnectionWindow(65_535.bytes))
        val (stream, events) = rig.open(get)
        rig.frames()
        rig.feed(headers(1, 0, status200) + data(1, "a".repeat(100)))
        // This side cancels; the server's frames cross the RST_STREAM on the wire.
        rig.client.cancel(stream)
        assertIs<End.WeReset>(events.end)
        // Before the RST_STREAM is written (the slot still owes it) and after (the slot is gone): both are ignored.
        rig.feed(data(1, big))
        val first = rig.frames()
        assertEquals(0x8L, rig.resetCode(first, 1))
        rig.feed(data(1, big) + headers(1, END_STREAM, literal("t", "1")) + data(1, big, END_STREAM))
        val second = rig.frames()
        assertEquals(-1L, rig.goAwayCode(first + second))
        // 100 read before + 3 x 16000 after: every octet the server spent of the connection window comes back.
        assertEquals(48_100L, connectionCredit(first + second), "the connection window accounts for all 48100 octets")
        assertTrue(rig.alive())
        assertEquals(1, events.ended, "the cancelled exchange ended once")
    }

    @Test
    fun theConnectionWindowIsHeldToTheOctetAfterACancelledStreamsDataCrossesTheReset() {
        // 48000 octets arrive after the cancel was decided: all of them come back as connection credit.
        val rig = Rig(settings = H2Settings.Default.withConnectionWindow(65_535.bytes))
        val (stream, _) = rig.open(get)
        rig.frames()
        rig.client.cancel(stream)
        rig.feed(headers(1, 0, status200) + data(1, big) + data(1, big) + data(1, big))
        val frames = rig.frames()
        assertEquals(0x8L, rig.resetCode(frames, 1))
        assertEquals(48_000L, connectionCredit(frames))
        assertTrue(rig.alive())
    }

    @Test
    fun aRequestThatNeverLeftIsCancelledWithoutAFrameAndItsLateAnswerCannotArrive() {
        val rig = Rig()
        val (stream, events) = rig.open(get)
        rig.client.cancel(stream)
        assertIs<End.WeReset>(events.end)
        rig.frames()
        assertTrue(rig.alive())
    }

    @Test
    fun frameOfAStreamThisSideResetItselfIsIgnoredToo() {
        // A stream error of ours (DATA before the head) is a reset of ours: the server's DATA already in flight is ignored.
        val rig = Rig(settings = H2Settings.Default.withConnectionWindow(65_535.bytes))
        val (_, events) = rig.open(get)
        rig.frames()
        rig.feed(data(1, "x".repeat(10)))
        assertIs<H2Violation.Message>(events.end)
        val frames = rig.frames()
        assertEquals(H2Code.ProtocolError.wire, rig.resetCode(frames, 1))
        rig.feed(data(1, big) + data(1, big) + data(1, big, END_STREAM))
        val more = rig.frames()
        assertEquals(-1L, rig.goAwayCode(frames + more))
        assertEquals(48_010L, connectionCredit(frames + more))
        assertTrue(rig.alive())
    }

    @Test
    fun dataAfterThePeersResetIsAStreamErrorOfStreamClosedAndTheConnectionCarriesOn() {
        val rig = Rig(settings = H2Settings.Default.withConnectionWindow(65_535.bytes))
        rig.open(get)
        rig.frames()
        rig.feed(headers(1, 0, status200) + frame(RST_STREAM, 0, 1, int32(8)) + data(1, big) + data(1, big) + data(1, big))
        val frames = rig.frames()
        assertEquals(H2Code.StreamClosed.wire, rig.resetCode(frames, 1))
        assertEquals(-1L, rig.goAwayCode(frames))
        assertEquals(48_000L, connectionCredit(frames), "the late DATA still spent the connection window")
        assertTrue(rig.alive())
    }

    @Test
    fun headersAfterThePeersResetStillFeedTheHpackTableAndAreAStreamError() {
        val rig = Rig()
        rig.open(get)
        rig.open(get)
        rig.frames()
        rig.feed(frame(RST_STREAM, 0, 1, int32(8)))
        // A late block with an indexed literal the next response uses: the table must have followed it.
        rig.feed(frame(HEADERS, END_HEADERS, 1, status200 + bytes(0x40) + bytes(1) + ascii("k") + bytes(1) + ascii("v")))
        val frames = rig.frames()
        assertEquals(H2Code.StreamClosed.wire, rig.resetCode(frames, 1))
        // 62 is the entry just added.
        rig.feed(headers(3, END_STREAM, status200, bytes(0xBE)))
        assertTrue(rig.log.any { it == "s head 200 [k=v]" }, rig.log.toString())
        assertEquals(-1L, rig.goAwayCode(frames))
    }

    @Test
    fun framesAfterBothSidesEndedAreAConnectionErrorOfStreamClosed() {
        val rig = Rig()
        rig.open(get)
        rig.frames()
        rig.feed(headers(1, END_STREAM, status200) + data(1, "late"))
        assertEquals(H2Code.StreamClosed.wire, rig.goAwayCode(rig.frames()))
    }

    @Test
    fun aFrameAfterThePeerEndedWhileThisSidesRequestRunsIsAStreamErrorThatStopsTheRequest() {
        val rig = Rig(hello = settings(0x4 to 4L) + settingsAck)
        rig.frames()
        val content = Scripted(listOf("0123456789"))
        val (_, events) = rig.open(request(Method.Post, "/", "host" to "h"), content)
        rig.frames()
        // The server answered early (§8.1) and then sent a frame the half-closed (remote) stream may not carry.
        rig.feed(headers(1, END_STREAM, status200) + data(1, "late"))
        val frames = rig.frames()
        assertEquals(H2Code.StreamClosed.wire, rig.resetCode(frames, 1))
        assertEquals(-1L, rig.goAwayCode(frames))
        assertIs<End.PeerFinished>(events.end)
        rig.feed(frame(WINDOW_UPDATE, 0, 1, int32(100)))
        assertEquals(0, rig.frames().count { it.type == DATA }, "the request sends nothing after its reset")
        assertTrue(rig.alive())
    }

    @Test
    fun anIdOlderThanTheRememberedFinishedStreamsIsIgnoredNotAnError() {
        // The client remembers the last 32 streams the peer finished. A frame on an older finished stream is ignored (§5.1 lets a
        // closed stream's late frames be dropped) and its window credited; on a remembered one it is the connection error.
        val rig = Rig()
        for (i in 0 until 34) {
            val id = 1 + 2 * i
            rig.open(get)
            rig.frames()
            rig.feed(headers(id, END_STREAM, status200))
        }
        rig.feed(data(1, "old"))
        val old = rig.frames()
        assertEquals(-1L, rig.goAwayCode(old), "stream 1 is older than the 32 remembered")
        assertTrue(rig.alive())
        rig.feed(data(67, "new"))
        assertEquals(H2Code.StreamClosed.wire, rig.goAwayCode(rig.frames()), "stream 67 is remembered")
    }

    @Test
    fun peerFlooringAClosedStreamWithFramesFailsTheConnectionOnceTheResetsPile() {
        val rig = Rig()
        rig.open(get)
        rig.frames()
        rig.feed(frame(RST_STREAM, 0, 1, int32(8)))
        // Eight owed RST_STREAMs fit in one turn (a flush follows each turn); a ninth in the same turn fails the connection.
        var eight = ByteArray(0)
        repeat(8) { eight += data(1, "x") }
        rig.feed(eight)
        assertFalse(rig.h.isEnded)
        assertEquals(8, rig.frames().count { it.type == RST_STREAM && it.stream == 1 && it.int(0) == H2Code.StreamClosed.wire })
        rig.feed(eight + data(1, "x"))
        assertEquals(
            H2Code.EnhanceYourCalm.wire,
            rig.goAwayCode(rig.frames()),
            "a peer flooding a closed stream is told to calm down (CVE-2019-9514)",
        )
    }
}
