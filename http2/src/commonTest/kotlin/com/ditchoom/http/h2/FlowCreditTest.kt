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
 * Flow-control credit follows the caller's release of a piece, not its delivery (RFC 9113 §5.2, §6.9): a consumer
 * that holds a stream's pieces stops that stream at its window and no other, and the connection's credit for a stream
 * that ends with pieces held comes back once, either when they are released or, for a reset stream, at the reset.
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
        assertEquals(emptyList(), updates(held, 0), "nor for the connection: $held")

        rig.feed(dataOf(3, 10_000) + dataOf(3, 10_000))
        val first = rig.frames()
        assertEquals(listOf(20_000L), updates(first, 3), "stream 3's released pieces credit stream 3: $first")
        assertEquals(emptyList(), updates(first, 0), "20 000 released octets are under half the connection window: $first")

        rig.feed(dataOf(3, 10_000) + dataOf(3, 10_000, END_STREAM))
        val second = rig.frames()
        assertEquals(listOf(40_000L), updates(second, 0), "the connection is credited with stream 3's octets only: $second")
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
    fun cancellingAStreamWithHeldPiecesReturnsTheConnectionsCreditOnce() {
        val rig = Rig(settings(50_000))
        val (sa, a) = rig.hold("a")
        rig.frames()
        rig.feed(headers(1, 0, status200))
        repeat(4) { rig.feed(dataOf(1, 10_000)) }
        assertTrue(rig.frames().none { it.type == WINDOW_UPDATE }, "nothing credited while held")
        rig.client.cancel(sa)
        val cancelled = rig.frames()
        assertEquals(H2Code.Cancel.wire, rig.resetCode(cancelled, 1), "$cancelled")
        assertEquals(listOf(40_000L), updates(cancelled, 0), "the reset stream's held octets go back to the connection: $cancelled")
        a.releaseAll()
        val released = rig.frames()
        assertTrue(released.none { it.type == WINDOW_UPDATE }, "and are not credited again on release: $released")
    }

    @Test
    fun aPeerResetOfAStreamWithHeldPiecesReturnsTheConnectionsCreditOnce() {
        val rig = Rig(settings(50_000))
        val (_, a) = rig.hold("a")
        rig.frames()
        rig.feed(headers(1, 0, status200))
        repeat(4) { rig.feed(dataOf(1, 10_000)) }
        assertTrue(rig.frames().none { it.type == WINDOW_UPDATE })
        rig.feed(frame(RST_STREAM, 0, 1, int32(H2Code.InternalError.wire)))
        assertIs<End.PeerReset>(a.end)
        assertEquals(listOf(40_000L), updates(rig.frames(), 0))
        a.releaseAll()
        assertTrue(rig.frames().none { it.type == WINDOW_UPDATE })
    }

    @Test
    fun aFinishedStreamsHeldPiecesCreditTheConnectionOnReleaseAndNeverTheStreamNowInItsPlace() {
        val rig = Rig(settings(50_000, streams = 1))
        val (_, a) = rig.hold("a")
        rig.frames()
        rig.feed(headers(1, 0, status200))
        repeat(3) { rig.feed(dataOf(1, 10_000)) }
        rig.feed(dataOf(1, 10_000, END_STREAM))
        assertIs<End.PeerFinished>(a.end)
        assertTrue(rig.frames().none { it.type == WINDOW_UPDATE }, "the response is whole but still held")

        // The one stream place is free again: stream 3 takes it while stream 1's pieces are still out.
        val (_, b) = rig.hold("b")
        rig.frames()
        rig.feed(headers(3, 0, status200) + dataOf(3, 10_000))
        a.releaseAll()
        val released = rig.frames()
        // 50 000 received, 15 535 left to the server: the update goes once what is owed reaches what it has left (two
        // pieces released); the other 20 000 wait for the usual half window.
        assertEquals(listOf(20_000L), updates(released, 0), "stream 1's octets credit the connection: $released")
        assertEquals(emptyList(), updates(released, 3), "and never stream 3, which holds its own: $released")
        b.releaseAll()
    }

    @Test
    fun piecesHeldPastHalfTheConnectionWindowNeverStopAnotherStream() {
        // Stream 1 holds 40 000 of a 65 535 connection window: the half-window rule alone would leave stream 3 too little
        // credit to ever reach it, and stream 3 would stop at the connection's window though it releases everything.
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
}
