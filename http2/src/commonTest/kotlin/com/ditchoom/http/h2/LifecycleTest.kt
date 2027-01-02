package com.ditchoom.http.h2

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.http.BodySent
import com.ditchoom.http.MessageContent
import com.ditchoom.http.Method
import com.ditchoom.http.RequestUnfinished
import com.ditchoom.outcome.End
import com.ditchoom.outcome.LossKind
import com.ditchoom.sansio.Mark
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * A stream's life when events cross: each test forces one order of a command, a frame and the link, the orders a
 * real link produces in some run. Deterministic by construction: the harness runs every call in the order written.
 */
class LifecycleTest {
    private val get = request(Method.Get, "/", "host" to "h")

    @Test
    fun goAwayRefusesTheStreamsAboveItsLastIdAndLetsTheOthersFinish() {
        // §6.8: streams above last-stream-id were not processed: REFUSED_STREAM, safe to send again (§8.7).
        val rig = Rig()
        val (_, a) = rig.open(get, name = "a")
        val (_, b) = rig.open(get, name = "b")
        val (_, c) = rig.open(get, name = "c")
        rig.frames()
        rig.feed(frame(GOAWAY, 0, 0, int32(3) + int32(0) + ascii("bye")))
        assertEquals(H2Code.RefusedStream, assertIs<End.PeerReset>(c.end).code)
        assertEquals(0, a.ended + b.ended)
        assertEquals(H2Open.Closed, rig.client.send(get, MessageContent.None, Recorded(rig.log, "late")))
        rig.feed(headers(1, END_STREAM, status200))
        rig.feed(headers(3, END_STREAM, status200))
        assertIs<End.PeerFinished>(a.end)
        assertIs<End.PeerFinished>(b.end)
        rig.h.flush()
        assertTrue(rig.h.writtenHex().endsWith("|Finished|"), "the link finishes once the last stream ends")
        val verdict = assertIs<End.PeerClosed>(rig.client.verdict(End.WeFinished))
        assertEquals(H2Code.NoError, verdict.code)
        assertEquals("bye", (verdict.reason as com.ditchoom.outcome.PeerReason.Text).text)
    }

    @Test
    fun aStreamTheLinkCutsAfterGoAwayEndsWithTheLinkNotAsRefused() {
        // The stream at or below last-stream-id may have been processed: never reported as safe to resend.
        val rig = Rig()
        val (_, a) = rig.open(get, name = "a")
        rig.frames()
        rig.feed(frame(GOAWAY, 0, 0, int32(1) + int32(0x2)))
        rig.h.lose()
        assertIs<End.Lost>(a.end)
        assertEquals(H2Code.InternalError, assertIs<End.PeerClosed>(rig.client.verdict(End.Lost(LossKind.Other))).code)
    }

    @Test
    fun aRequestAfterTheAnnouncingGoAwayIsToldThePeerSaidGoodbyeNotThatWeFinished() {
        // RFC 9113 6.8: a server's first GOAWAY names the largest id (it is only the warning), its final one the real last id. A request
        // made between them opens no stream; it is reported as the peer's goodbye (not processed), never as our own finish.
        val rig = Rig()
        rig.frames()
        rig.feed(frame(GOAWAY, 0, 0, int32(0x7FFF_FFFF) + int32(0)))
        assertEquals(H2Open.Closed, rig.client.send(get, MessageContent.None, Recorded(rig.log, "late")))
        assertEquals(H2Code.NoError, assertIs<End.PeerClosed>(rig.client.verdict(End.WeFinished)).code)
    }

    @Test
    fun goAwayBetweenSendAndFlushRefusesAStreamThatWasNeverWritten() {
        val rig = Rig()
        rig.frames()
        rig.feed(frame(GOAWAY, 0, 0, int32(0) + int32(0)))
        assertEquals(H2Open.Closed, rig.client.send(get, MessageContent.None, Recorded(rig.log, "x")))
    }

    @Test
    fun goAwayArrivingAfterSendButBeforeTheHeadIsWrittenRefusesIt() {
        val rig = Rig()
        rig.frames()
        val (_, a) = rig.open(get, name = "a")
        // The head is owed but not yet written: GOAWAY(last 0) arrives in the same turn as the next bytes.
        rig.h.feed(buffer(frame(GOAWAY, 0, 0, int32(0) + int32(0))))
        assertEquals(H2Code.RefusedStream, assertIs<End.PeerReset>(a.end).code)
        val frames = parseFrames(rig.h.writtenBytes())
        assertTrue(frames.none { it.type == HEADERS }, "no HEADERS for a refused stream: $frames")
    }

    @Test
    fun cancelBeforeTheHeadIsWrittenSendsNothing() {
        val rig = Rig()
        rig.frames()
        val (stream, a) = rig.open(get)
        rig.client.cancel(stream)
        assertIs<End.WeReset>(a.end)
        assertEquals(emptyList(), rig.frames().map { it.type }, "nothing names a stream the server never saw")
    }

    @Test
    fun dataForACancelledStreamIsDroppedAndItsWindowCreditedBack() {
        val rig = Rig(settings = H2Settings.Default.withConnectionWindow(65_535.bytes))
        val (stream, a) = rig.open(get)
        rig.frames()
        rig.feed(headers(1, 0, status200))
        rig.client.cancel(stream)
        rig.frames()
        repeat(4) { rig.feed(data(1, "z".repeat(10_000))) }
        assertEquals(1, a.ended, "the cancelled exchange ends once")
        assertEquals("", a.body.toString())
        val update = rig.frames().single { it.type == WINDOW_UPDATE }
        assertEquals(0, update.stream)
        assertEquals(40_000L, update.int(0), "§6.9: DATA on a closed stream still counts against the connection")
    }

    @Test
    fun aCompleteResponseThenResetNoErrorStopsTheRequestContentAndKeepsTheFinishedEnd() {
        // §8.1: the server answered whole and asks the client to stop sending with RST_STREAM(NO_ERROR).
        val rig = Rig(hello = settings(0x4 to 3L) + settingsAck)
        rig.frames()
        val content = Scripted(listOf("0123456789"))
        val (_, a) = rig.open(request(Method.Post, "/", "host" to "h"), content)
        rig.frames()
        rig.feed(headers(1, END_STREAM, bytes(0x89)))
        assertIs<End.PeerFinished>(a.end)
        rig.feed(frame(RST_STREAM, 0, 1, int32(0)))
        rig.feed(frame(WINDOW_UPDATE, 0, 0, int32(100)))
        assertTrue(rig.frames().none { it.type == DATA }, "no content after the reset")
        assertEquals(1, a.ended)
        assertTrue(!content.finished)
    }

    @Test
    fun aResponseThatEndsBeforeTheRequestDoesKeepsSendingUnlessReset() {
        val rig = Rig(hello = settings(0x4 to 3L) + settingsAck)
        rig.frames()
        val content = Scripted(listOf("abcdef"))
        val (_, a) = rig.open(request(Method.Post, "/", "host" to "h"), content)
        rig.frames()
        rig.feed(headers(1, END_STREAM, bytes(0x89)))
        assertIs<End.PeerFinished>(a.end)
        rig.feed(frame(WINDOW_UPDATE, 0, 1, int32(10)))
        assertEquals(listOf("def", ""), rig.frames().filter { it.type == DATA }.map { it.payload.decodeToString() })
        assertTrue(content.finished)
    }

    @Test
    fun theLinkLostWithStreamsInFlightEndsEachOnce() {
        val rig = Rig()
        val (_, a) = rig.open(get, name = "a")
        val (_, b) = rig.open(get, name = "b")
        rig.frames()
        rig.feed(headers(1, 0, status200))
        rig.h.lose()
        assertIs<End.Lost>(a.end)
        assertIs<End.Lost>(b.end)
        assertEquals(1, a.ended)
        assertEquals(1, b.ended)
    }

    @Test
    fun thePeerFinishingBetweenFramesEndsTheStreamsAsLost() {
        val rig = Rig()
        val (_, a) = rig.open(get)
        rig.frames()
        rig.h.finish()
        assertIs<End.Lost>(a.end)
    }

    @Test
    fun thePeerFinishingInsideAFrameIsATruncation() {
        val rig = Rig()
        val (_, a) = rig.open(get)
        rig.frames()
        val f = headers(1, END_STREAM, status200, literal("x", "y"))
        rig.h.feed(buffer(f.copyOfRange(0, 12)), Mark.Finished)
        val end = assertIs<End.Truncated>(a.end)
        assertEquals(H2Frame.Frame, end.at)
        assertEquals(12L, end.receivedBytes)
        assertEquals(f.size.toLong(), end.expectedBytes)
    }

    @Test
    fun theServerResettingWhileContentIsHeldByTheWindowEndsTheExchange() {
        val rig = Rig(hello = settings(0x4 to 2L) + settingsAck)
        rig.frames()
        val content = Scripted(listOf("abcdef"))
        val (_, a) = rig.open(request(Method.Post, "/", "host" to "h"), content)
        rig.frames()
        rig.feed(frame(RST_STREAM, 0, 1, int32(0x7)))
        assertEquals(H2Code.RefusedStream, assertIs<End.PeerReset>(a.end).code)
        rig.feed(frame(WINDOW_UPDATE, 0, 0, int32(100)))
        assertTrue(rig.frames().none { it.type == DATA })
        assertEquals(1, a.ended)
    }

    @Test
    fun aConnectionErrorEndsEveryStreamOnceAndSendsOneGoAway() {
        val rig = Rig()
        val (_, a) = rig.open(get, name = "a")
        val (_, b) = rig.open(get, name = "b")
        rig.frames()
        rig.feed(frame(PING, 0, 0, ByteArray(3)) + frame(PING, 0, 0, ByteArray(3)))
        val frames = rig.frames()
        assertEquals(1, frames.count { it.type == GOAWAY })
        assertEquals(1, a.ended)
        assertEquals(1, b.ended)
        assertEquals(H2Code.FrameSizeError, assertIs<End.Violated>(a.end).code)
        assertTrue(rig.h.hasRefused)
    }

    @Test
    fun streamsOpenedBeforeThePrefaceIsWrittenGoOutAfterIt() {
        val client = H2Client(H2Settings.Default, com.ditchoom.http.Scheme.Http, BufferFactory.managed())
        val events = Recorded(ArrayList(), "a")
        client.send(get, MessageContent.None, events)
        val h =
            com.ditchoom.sansio.testkit
                .MachineHarness(client)
        h.room(1 shl 16)
        val frames = parseFrames(h.writtenBytes())
        assertEquals(listOf(SETTINGS, WINDOW_UPDATE, HEADERS), frames.map { it.type })
    }

    @Test
    fun headsGoOutInStreamOrderWhateverSlotsTheyHold() {
        // §5.1.1: a higher id first would implicitly close the lower one (a server answers STREAM_CLOSED). Stream 3 is
        // held by a full outlet in the second slot while stream 5 takes the first, freed by stream 1.
        val rig = Rig()
        rig.open(get, name = "a")
        rig.frames()
        rig.h.room(0)
        rig.open(get, name = "b")
        rig.feed(headers(1, END_STREAM, status200))
        rig.open(get, name = "c")
        rig.h.room(1 shl 20)
        val ids = parseFrames(rig.h.writtenBytes()).filter { it.type == HEADERS }.map { it.stream }
        assertEquals(listOf(3, 5), ids)
    }

    @Test
    fun aFailureAfterOurOrderlyFinishWritesNothingMore() {
        // GOAWAY(last 0) with nothing open: we finish in order; then the peer's FIN cuts a frame short.
        val rig = Rig()
        rig.feed(frame(GOAWAY, 0, 0, int32(0) + int32(0)))
        assertTrue(rig.h.writtenHex().endsWith("|Finished|"))
        rig.h.feed(buffer(frame(PING, 0, 0, ByteArray(8)).copyOfRange(0, 5)), Mark.Finished)
        assertTrue(rig.h.isEnded, "aborted, nothing written after Finished")
        assertIs<End.Truncated>(rig.client.verdict(End.Lost(LossKind.Other)))
    }

    @Test
    fun cancelHalfWayThroughAnUploadResetsTheStreamWithCancelAndLeavesTheConnectionAndTheOthers() {
        // Answer 4: the server must never read a cut upload as complete. The window holds the content at two bytes.
        val rig = Rig(hello = settings(0x4 to 2L) + settingsAck)
        rig.frames()
        val (up, a) = rig.open(request(Method.Post, "/", "host" to "h"), Scripted(listOf("abcdef")), name = "up")
        val (_, other) = rig.open(get, name = "other")
        val before = rig.frames()
        assertTrue(before.any { it.stream == 1 && it.type == DATA }, "part of the upload left: $before")
        rig.client.cancel(up)
        val after = rig.frames()
        assertEquals(H2Code.Cancel.wire.toLong(), rig.resetCode(after, 1), "RST_STREAM(CANCEL), not END_STREAM: $after")
        assertTrue((before + after).none { it.stream == 1 && it.flags and END_STREAM != 0 && it.type == DATA }, "the cut upload never ends")
        assertEquals(-1L, rig.goAwayCode(after), "the connection goes on")
        assertEquals(H2Code.Cancel, assertIs<End.WeReset>(a.end).code)
        rig.feed(headers(3, END_STREAM, status200))
        assertIs<End.PeerFinished>(other.end)
    }

    @Test
    fun unfinishedNamesWhatNoResponseHeadAnsweredAsNotSentOrSentNoAckAndGoAwayRefusalsAreNotListedAgain() {
        // Stream 1: head and part of its content left; stream 3: answered; stream 5: above the GOAWAY, refused (already told to its events).
        val rig = Rig(hello = settings(0x4 to 2L) + settingsAck)
        rig.frames()
        rig.open(request(Method.Post, "/", "host" to "h"), Scripted(listOf("abcdef")), name = "up")
        rig.open(get, name = "answered")
        rig.open(get, name = "refused")
        rig.frames()
        rig.feed(headers(3, END_STREAM, status200))
        rig.feed(frame(GOAWAY, 0, 0, int32(3) + int32(0)))
        val owed = rig.client.unfinished()
        val only = assertIs<RequestUnfinished.SentNoAck>(owed.single(), "$owed")
        assertEquals(1L, only.id)
        assertEquals(2L, assertIs<BodySent.Counted>(only.bodySent).bytes.inWholeBytes, "what the window let out")
    }

    @Test
    fun aResponseHeadProvesOnlyTheHeadSoARequestWhoseContentWasStillGoingOutIsOwedUnlessTheServerStoppedIt() {
        // Stream 1 is answered with a 200 head while its content goes on (owed: the head proves only the head); stream 3 with a 413 (the server stopped the content).
        val rig = Rig(hello = settings(0x4 to 2L) + settingsAck)
        rig.frames()
        rig.open(request(Method.Post, "/", "host" to "h"), Scripted(listOf("abcdef")), name = "ok")
        rig.open(request(Method.Post, "/", "host" to "h"), Scripted(listOf("abcdef")), name = "refused")
        rig.frames()
        rig.feed(headers(1, 0, status200))
        // HPACK: a literal :status (name index 8) of 413, not indexed.
        rig.feed(headers(3, 0, bytes(0x08, 0x03, 0x34, 0x31, 0x33)))
        val owed = rig.client.unfinished()
        val only = assertIs<RequestUnfinished.SentNoAck>(owed.single(), "$owed")
        assertEquals(1L, only.id, "the 200 did not stop its content; the 413 did")
    }

    @Test
    fun aStreamWhoseHeadWasNeverWrittenIsNotSent() {
        val rig = Rig(room = 0, hello = ByteArray(0))
        rig.open(get, name = "a")
        val only = assertIs<RequestUnfinished.NotSent>(rig.client.unfinished().single())
        assertEquals(1L, only.id)
    }
}
