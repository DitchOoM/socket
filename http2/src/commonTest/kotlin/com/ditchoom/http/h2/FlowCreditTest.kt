package com.ditchoom.http.h2

import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.http.Method
import com.ditchoom.http.ReceivedHead
import com.ditchoom.http.ResponseEvents
import com.ditchoom.outcome.End
import com.ditchoom.sansio.Fields
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * A stream's credit follows the caller's release of a piece, not its delivery (RFC 9113 §5.2, §6.9): a consumer that holds a stream's
 * pieces stops that stream at its window and no other. The connection's comes back as the content arrives, once, whatever becomes of the
 * stream and of the pieces.
 */
class FlowCreditTest {
    private val get = request(Method.Get, "/", "host" to "h")

    /** Keeps every piece until [releaseAll]. */
    private class Holding : ResponseEvents<ReceivedHead> {
        val pieces = ArrayList<ByteSegments>()
        var bytes = 0L
        var end: End = End.WeFinished
        var ended = 0

        override fun head(response: ReceivedHead) = Unit

        override fun piece(content: ByteSegments) {
            bytes += content.size.inWholeBytes.toInt()
            pieces.add(content)
        }

        override fun ended(
            end: End,
            trailers: Fields,
        ) {
            this.end = end
            ended++
        }

        fun releaseAll() {
            for (p in pieces) p.close()
            pieces.clear()
        }
    }

    private fun Rig.hold(name: String): Pair<H2Stream, Holding> {
        val events = Holding()
        val stream = client.send(get, com.ditchoom.http.MessageContent.None, events).fold({ it }, { error("busy") }, { error("closed") })
        return stream to events
    }

    private fun dataOf(
        stream: Int,
        n: Int,
        flags: Int = 0,
    ): ByteArray = frame(DATA, flags, stream, ByteArray(n) { 'x'.code.toByte() })

    private fun updates(
        frames: List<Frame>,
        stream: Int,
    ): List<Long> = frames.filter { it.type == WINDOW_UPDATE && it.stream == stream }.map { it.int(0) }

    private fun settings(
        streamWindow: Int,
        streams: Int = 100,
    ) = H2Settings.Default
        .withStreamWindow(streamWindow.bytes)
        .withConnectionWindow(65_535.bytes)
        .withMaxConcurrentStreams(streams)

    @Test
    fun aConsumerHoldingOneStreamsPiecesDoesNotStallAnother() {
        val rig = Rig(settings(20_000))
        val (_, a) = rig.hold("a")
        val (_, b) = rig.open(get, name = "b")
        rig.frames()
        rig.feed(headers(1, 0, status200) + headers(3, 0, status200))
        rig.feed(dataOf(1, 10_000) + dataOf(1, 10_000))
        assertEquals(20_000L, a.bytes)
        val held = rig.frames()
        assertEquals(emptyList(), updates(held, 1), "no credit for stream 1 while its pieces are held: $held")
        assertEquals(emptyList(), updates(held, 0), "20 000 octets are under half the connection window: $held")

        rig.feed(dataOf(3, 10_000) + dataOf(3, 10_000))
        val first = rig.frames()
        assertEquals(listOf(20_000L), updates(first, 3), "stream 3's released pieces credit stream 3: $first")
        assertEquals(listOf(40_000L), updates(first, 0), "the connection is credited with what arrived on both: $first")

        rig.feed(dataOf(3, 10_000) + dataOf(3, 10_000, END_STREAM))
        val second = rig.frames()
        assertEquals(emptyList(), updates(second, 0), "again under half the connection window: $second")
        assertEquals(40_000, b.body.length)
        assertIs<End.PeerFinished>(b.end)
        assertEquals(0, a.ended, "stream 1 is untouched")
        assertTrue((held + first + second).none { it.type == RST_STREAM || it.type == GOAWAY }, "no error anywhere")
        a.releaseAll()
    }

    @Test
    fun heldPiecesStopTheirStreamAtItsWindow() {
        val rig = Rig(settings(20_000))
        val (_, a) = rig.hold("a")
        rig.frames()
        rig.feed(headers(1, 0, status200) + dataOf(1, 10_000) + dataOf(1, 10_000))
        assertEquals(emptyList(), updates(rig.frames(), 1))
        // §6.9.1: a sender must not pass the window; the window was not reopened, so one more octet is a stream error.
        rig.feed(dataOf(1, 1))
        val frames = rig.frames()
        assertEquals(H2Code.FlowControlError.wire, rig.resetCode(frames, 1), "$frames")
        val end = assertIs<End.Violated>(a.end)
        assertEquals(H2Code.FlowControlError, end.code)
        a.releaseAll()
    }

    @Test
    fun releasingHeldPiecesReopensTheirStreamWithoutAnotherEvent() {
        val rig = Rig(settings(20_000))
        val (_, a) = rig.hold("a")
        rig.frames()
        rig.feed(headers(1, 0, status200) + dataOf(1, 10_000) + dataOf(1, 10_000))
        assertEquals(emptyList(), updates(rig.frames(), 1))
        a.releaseAll()
        // No flush asked for: the release itself woke the lane, as a release on another thread does through a pump.
        val woken = parseFrames(rig.h.writtenBytes())
        // Each release is its own wake: half the window released is enough for an update, so one goes out per piece.
        assertEquals(listOf(10_000L, 10_000L), updates(woken, 1), "$woken")
        rig.feed(dataOf(1, 10_000, END_STREAM))
        assertIs<End.PeerFinished>(a.end)
        assertEquals(30_000L, a.bytes)
        a.releaseAll()
    }

    @Test
    fun aCancelledStreamsContentIsCreditedToTheConnectionOnce() {
        val rig = Rig(settings(50_000))
        val (sa, a) = rig.hold("a")
        rig.frames()
        rig.feed(headers(1, 0, status200))
        repeat(4) { rig.feed(dataOf(1, 10_000)) }
        val arrived = rig.frames()
        assertEquals(listOf(40_000L), updates(arrived, 0), "the connection's credit does not wait for the reader: $arrived")
        assertEquals(emptyList(), updates(arrived, 1), "the stream's does: $arrived")
        rig.client.cancel(sa)
        val cancelled = rig.frames()
        assertEquals(H2Code.Cancel.wire, rig.resetCode(cancelled, 1), "$cancelled")
        assertTrue(cancelled.none { it.type == WINDOW_UPDATE }, "not credited again at the reset: $cancelled")
        a.releaseAll()
        val released = rig.frames()
        assertTrue(released.none { it.type == WINDOW_UPDATE }, "nor on release: $released")
    }

    @Test
    fun contentOfAStreamThePeerResetIsCreditedToTheConnectionOnce() {
        val rig = Rig(settings(50_000))
        val (_, a) = rig.hold("a")
        rig.frames()
        rig.feed(headers(1, 0, status200))
        repeat(4) { rig.feed(dataOf(1, 10_000)) }
        assertEquals(listOf(40_000L), updates(rig.frames(), 0))
        rig.feed(frame(RST_STREAM, 0, 1, int32(H2Code.InternalError.wire)))
        assertIs<End.PeerReset>(a.end)
        assertTrue(rig.frames().none { it.type == WINDOW_UPDATE })
        a.releaseAll()
        assertTrue(rig.frames().none { it.type == WINDOW_UPDATE })
    }

    @Test
    fun aFinishedStreamsHeldPiecesNeverCreditTheStreamNowInItsPlace() {
        val rig = Rig(settings(50_000, streams = 1))
        val (_, a) = rig.hold("a")
        rig.frames()
        rig.feed(headers(1, 0, status200))
        repeat(3) { rig.feed(dataOf(1, 10_000)) }
        rig.feed(dataOf(1, 10_000, END_STREAM))
        assertIs<End.PeerFinished>(a.end)
        val whole = rig.frames()
        assertEquals(emptyList(), updates(whole, 1), "a stream that is over needs no credit: $whole")

        // The one stream place is free again: stream 3 takes it while stream 1's pieces are still out.
        val (_, b) = rig.hold("b")
        rig.frames()
        rig.feed(headers(3, 0, status200) + dataOf(3, 10_000))
        a.releaseAll()
        val released = rig.frames()
        assertTrue(released.none { it.type == WINDOW_UPDATE }, "stream 3 holds its own, and the connection had its credit: $released")
        b.releaseAll()
    }

    @Test
    fun anAnswerThatIsOverTakesAPlaceForEachWholeWindowOfItNobodyReads() {
        val rig = Rig(settings(WINDOW, streams = 2))
        val (_, a) = rig.hold("a")
        rig.frames()
        rig.feed(headers(1, 0, status200) + dataOf(1, WINDOW, END_STREAM))
        assertIs<End.PeerFinished>(a.end)
        val (_, b) = rig.hold("b")
        assertEquals("busy", rig.asked(), "one place is stream 3's, the other is the held answer's")
        a.pieces.removeAt(0).close()
        assertEquals("opened", rig.asked(), "less than a window is held: its place is free")
        a.releaseAll()
        b.releaseAll()
    }

    /** What callers hold at most, however they come by it: every stream full, ended and unread, and every place asked for again. */
    @Test
    fun whatCallersHoldStaysUnderTheSettingsBound() {
        val settings = settings(WINDOW, streams = 4)
        val rig = Rig(settings)
        val held = ArrayList<Holding>()
        var turn = 0
        while (true) {
            val events = Holding()
            val id = rig.client.send(get, com.ditchoom.http.MessageContent.None, events).fold({ it.id }, { 0 }, { error("closed") })
            if (id == 0) break
            held.add(events)
            rig.frames()
            // Answers of one octet less than a window are as many as fit under one place.
            rig.feed(headers(id, 0, status200) + dataOf(id, if (turn++ % 2 == 0) WINDOW - 1 else WINDOW, END_STREAM))
        }
        val all = held.sumOf { it.bytes }
        assertTrue(all <= settings.mostHeld.inWholeBytes, "$all held, ${settings.mostHeld} is the bound")
        assertTrue(all > settings.mostHeld.inWholeBytes - 2 * WINDOW, "the bound is no larger than it needs to be: $all")
        for (h in held) h.releaseAll()
        assertEquals("opened", rig.asked())
    }

    private fun Rig.asked(): String =
        client.send(get, com.ditchoom.http.MessageContent.None, Holding()).fold({ "opened" }, { "busy" }, { "closed" })

    @Test
    fun piecesHeldPastHalfTheConnectionWindowNeverStopAnotherStream() {
        val rig = Rig(settings(50_000))
        val (_, a) = rig.hold("a")
        val (_, b) = rig.open(get, name = "b")
        rig.frames()
        rig.feed(headers(1, 0, status200) + headers(3, 0, status200))
        repeat(4) { rig.feed(dataOf(1, 10_000)) }
        var window = 65_535L - 40_000
        var sent = 0
        while (sent < 120_000) {
            val n = minOf(window, 5_000L).toInt()
            assertTrue(n > 0, "stream 3 stopped at the connection's window after $sent octets while stream 1 holds 40 000")
            rig.feed(dataOf(3, n))
            sent += n
            window -= n
            window += updates(rig.frames(), 0).sum()
        }
        assertEquals(120_000, b.body.length)
        assertEquals(40_000L, a.bytes)
        a.releaseAll()
    }

    /** Padding, content past its stream's window, content of a stream that is gone: each octet of the connection's comes back once. */
    @Test
    fun everyOctetOfTheConnectionComesBackOnce() {
        val rig = Rig(settings(20_000))
        val (_, a) = rig.hold("a")
        val (sb, _) = rig.hold("b")
        rig.frames()
        rig.feed(headers(1, 0, status200) + headers(3, 0, status200))
        var credited = 0L
        var sent = 0L

        fun feeds(
            stream: Int,
            payload: ByteArray,
            flags: Int = 0,
        ) {
            sent += payload.size
            rig.feed(frame(DATA, flags, stream, payload))
            credited += updates(rig.frames(), 0).sum()
        }
        feeds(1, byteArrayOf(99) + ByteArray(9_999), PADDED)
        rig.client.cancel(sb)
        repeat(3) { feeds(3, ByteArray(10_000)) }
        feeds(1, ByteArray(10_099))
        // One octet past stream 1's window (its padding was never the caller's), and then more for the stream that is reset now.
        feeds(1, ByteArray(1))
        assertEquals(H2Code.FlowControlError, assertIs<End.Violated>(a.end).code)
        feeds(1, ByteArray(10_000))
        a.releaseAll()
        credited += updates(rig.frames(), 0).sum()
        assertEquals(sent, credited + rig.client.link.connConsumed, "sent is what came back and what is still to go back")
    }

    private companion object {
        const val WINDOW = 10_000
    }
}
