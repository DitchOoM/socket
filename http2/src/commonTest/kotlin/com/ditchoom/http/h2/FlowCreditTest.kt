package com.ditchoom.http.h2

import com.ditchoom.http.Method
import com.ditchoom.http.ReceivedHead
import com.ditchoom.http.ResponseEvents
import com.ditchoom.sansio.End
import com.ditchoom.sansio.Kept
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
        val pieces = ArrayList<Kept>()
        var bytes = 0L
        var end: End<*> = End.ByUs.Finished
        var ended = 0

        override fun head(response: ReceivedHead) = Unit

        override fun piece(content: Kept) {
            bytes += content.bytes.remaining()
            pieces.add(content)
        }

        override fun ended(end: End<*>) {
            this.end = end
            ended++
        }

        fun releaseAll() {
            for (p in pieces) p.release()
            pieces.clear()
        }
    }

    private fun Rig.hold(name: String): Pair<H2Stream, Holding> {
        val events = Holding()
        val stream = client.send(get, com.ditchoom.http.RequestContent.None, events).fold({ it }, { error("busy") }, { error("closed") })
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
        .withStreamWindow(streamWindow)
        .withConnectionWindow(65_535)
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
        assertIs<End.ByPeer.Finished<*>>(b.end)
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
        assertEquals(H2Code.FlowControlError.raw, rig.resetCode(frames, 1), "$frames")
        val end = assertIs<End.Failed.Protocol.Violation<*>>(a.end)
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
        assertEquals(listOf(20_000L), updates(woken, 1), "$woken")
        rig.feed(dataOf(1, 10_000, END_STREAM))
        assertIs<End.ByPeer.Finished<*>>(a.end)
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
        assertEquals(H2Code.Cancel.raw, rig.resetCode(cancelled, 1), "$cancelled")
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
        rig.feed(frame(RST_STREAM, 0, 1, int32(H2Code.InternalError.raw)))
        assertIs<End.ByPeer.Reset<*>>(a.end)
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
        assertIs<End.ByPeer.Finished<*>>(a.end)
        assertTrue(rig.frames().none { it.type == WINDOW_UPDATE }, "the response is whole but still held")

        // The one stream place is free again: stream 3 takes it while stream 1's pieces are still out.
        val (_, b) = rig.hold("b")
        rig.frames()
        rig.feed(headers(3, 0, status200) + dataOf(3, 10_000))
        a.releaseAll()
        val released = rig.frames()
        assertEquals(listOf(40_000L), updates(released, 0), "stream 1's octets credit the connection: $released")
        assertEquals(emptyList(), updates(released, 3), "and never stream 3, which holds its own: $released")
        b.releaseAll()
    }
}
