package com.ditchoom.http.h2

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.managed
import com.ditchoom.http.HttpWatch
import com.ditchoom.http.Method
import com.ditchoom.outcome.End
import com.ditchoom.sansio.AllLayers
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.CloseAsker
import com.ditchoom.sansio.CloseWaits
import com.ditchoom.sansio.DrainStart
import com.ditchoom.sansio.Level
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Observation
import com.ditchoom.sansio.ReadBack
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.RecordingFile
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.WhenFull
import com.ditchoom.sansio.Where
import com.ditchoom.sansio.encodeFacts
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/**
 * What an HTTP/2 connection tells its observer, each fact forced on a scripted link: the order they come in and the fields they
 * carry. The same body runs on every platform.
 */
class Http2ObservedTests {
    private val recorder = Recorder(1.MiB, WhenFull.DropOldest)
    private val link = Where.Link("h2#1")

    private val clock =
        object : Clock {
            var reads = 0L

            override fun now(): Nanos = Nanos(++reads)

            override suspend fun sleepUntil(time: Nanos) = Unit
        }

    private fun watched(): HttpWatch =
        HttpWatch.of(
            Watch.of(listOf(Observation.Kept(AllLayers.Debug, recorder)), DrainStart { error("nothing is delivered live") }, clock),
            link,
        )

    private fun told() = recorder.recording().of(Http2).map { it.fact }

    private inline fun <reified T : Http2Observed> List<Http2Observed>.one(): T = filterIsInstance<T>().single()

    private val get = request(Method.Get, "/things?token=needle", "host" to "h", "authorization" to "pencil")

    @Test
    fun withNoObserverNothingIsToldAndTheConnectionStillWorks() {
        val rig = Rig()
        val (_, events) = rig.open(get)
        rig.frames()
        rig.feed(headers(1, END_STREAM, status200))
        assertIs<End.PeerFinished>(events.end)
        assertEquals(0, recorder.recording().all.size)
    }

    @Test
    fun theSettingsEachSideSentAndAckedAreToldInOrder() {
        val rig = Rig(hello = settings(0x3 to 100L, 0x4 to 1000L) + settingsAck, watch = watched())
        rig.frames()
        val facts = told()
        val sent = facts.filterIsInstance<H2SettingsSent>()
        assertEquals(listOf(H2Side.Us, H2Side.Peer), sent.map { it.side })
        assertEquals(listOf("MAX_CONCURRENT_STREAMS=100", "INITIAL_WINDOW_SIZE=1000"), sent[1].settings.map { it.toString() })
        val acks = facts.filterIsInstance<H2SettingsAcked>().map { it.side }
        assertTrue(H2Side.Peer in acks && H2Side.Us in acks, "$acks")
    }

    @Test
    fun aStreamIsToldOpenedThenAnsweredThenEndedWithItsPathAndNoQueryValue() {
        val rig = Rig(watch = watched())
        rig.open(get)
        rig.frames()
        rig.feed(headers(1, 0, status200))
        rig.feed(data(1, "abc", END_STREAM))
        val facts = told().filter { it is H2StreamOpened || it is H2StreamAnswered || it is H2StreamEnded }
        assertEquals(listOf("H2StreamOpened", "H2StreamAnswered", "H2StreamEnded"), facts.map { it::class.simpleName })
        val opened = facts[0] as H2StreamOpened
        assertEquals(Where.Stream(link, 1), opened.at)
        val text = opened.toString()
        assertTrue("GET" in text && "/things" in text, text)
        assertTrue("needle" !in text && "pencil" !in text, "no query value or header value in $text")
        assertEquals(200, (facts[1] as H2StreamAnswered).status)
        val ended = facts[2] as H2StreamEnded
        assertEquals(Level.Info, ended.level)
        assertEquals(3L, ended.received.inWholeBytes)
    }

    @Test
    fun aResetFromThePeerIsToldWithItsCodeAndEndsTheStreamAsAWarning() {
        val rig = Rig(watch = watched())
        rig.open(get)
        rig.frames()
        rig.feed(frame(RST_STREAM, 0, 1, int32(H2Code.Cancel.wire)))
        val facts = told()
        val reset = facts.one<H2StreamReset>()
        assertEquals(H2Side.Peer, reset.by)
        assertEquals(H2Code.Cancel, reset.code)
        assertEquals(Level.Warning, reset.level)
        assertEquals(Level.Warning, facts.one<H2StreamEnded>().level)
    }

    @Test
    fun aGoAwayTellsItsLastStreamItsCodeAndHowManyStreamsItCut() {
        val rig = Rig(watch = watched())
        rig.open(get)
        rig.open(get)
        rig.open(get)
        rig.frames()
        rig.feed(frame(GOAWAY, 0, 0, int32(1) + int32(0)))
        val goAway = told().one<H2GoAwayReceived>()
        assertEquals(1L, goAway.lastStream)
        assertEquals(H2Code.NoError, goAway.code)
        assertEquals(2, goAway.refused)
        assertEquals(2, told().filterIsInstance<H2StreamEnded>().size)
    }

    @Test
    fun aSendWindowThatStopsAStreamIsToldWhichWindowAndHowLongItHeld() {
        val rig = Rig(hello = settings(0x4 to 4L) + settingsAck, watch = watched())
        rig.frames()
        rig.open(request(Method.Post, "/", "host" to "h"), Scripted(listOf("0123456789")))
        rig.frames()
        val stalled = told().one<H2WindowStalled>()
        assertEquals(H2Window.Stream, stalled.window)
        assertEquals(Where.Stream(link, 1), stalled.at)
        assertTrue(told().none { it is H2WindowOpened }, "still stalled")
        rig.h.advance(5.milliseconds.inWholeNanoseconds)
        rig.feed(frame(WINDOW_UPDATE, 0, 1, int32(100)))
        rig.frames()
        val opened = told().one<H2WindowOpened>()
        assertEquals(H2Window.Stream, opened.window)
        assertTrue(opened.stalledFor >= 5.milliseconds, "${opened.stalledFor}")
    }

    @Test
    fun aConnectionWindowThatHoldsEveryStreamIsToldAsTheConnectionsWindow() {
        val rig = Rig(watch = watched())
        rig.frames()
        rig.open(request(Method.Post, "/", "host" to "h"), Scripted(listOf("x".repeat(70_000))))
        rig.frames()
        assertEquals(H2Window.Connection, told().one<H2WindowStalled>().window)
    }

    @Test
    fun aPingAndItsAckAreToldWithHowLongTheAnswerTook() {
        val rig = Rig(watch = watched())
        rig.frames()
        rig.h.probe()
        rig.h.flush()
        told().one<H2PingSent>()
        rig.h.advance(7.milliseconds.inWholeNanoseconds)
        val sent = rig.frames().single { it.type == PING }
        rig.feed(frame(PING, ACK, 0, sent.payload))
        val acked = told().one<H2PingAcked>()
        assertTrue(acked.took >= 7.milliseconds, "${acked.took}")
    }

    @Test
    fun aRuleThePeerBrokeIsToldAsRefusedAndOurGoAwayFollowsIt() {
        val rig = Rig(watch = watched())
        rig.frames()
        rig.feed(frame(PING, 0, 1, ByteArray(8)))
        rig.frames()
        val facts = told()
        val refused = facts.one<H2Refused>()
        assertEquals(Level.Problem, refused.level)
        val goAway = facts.one<H2GoAwaySent>()
        assertEquals(H2Code.ProtocolError, goAway.code)
        assertTrue(facts.indexOf(refused) < facts.indexOf(goAway))
    }

    @Test
    fun aCloseTheAppAsksIsToldWithTheStreamsItWaitsFor() {
        val rig = Rig(watch = watched())
        rig.open(get)
        rig.frames()
        rig.client.close()
        rig.client.close() // asked twice, told once: the second finds the connection already closing
        val asked = told().one<H2CloseAsked>()
        assertEquals(CloseAsker.App, asked.by)
        assertEquals(CloseWaits.StreamsInFlight, asked.waits)
        assertEquals(1, asked.streamsInFlight)
    }

    @Test
    fun aCloseWithNothingInFlightWaitsForNothing() {
        val rig = Rig(watch = watched())
        rig.frames()
        rig.client.close()
        assertEquals(CloseWaits.Nothing, told().one<H2CloseAsked>().waits)
    }

    @Test
    fun theFactsGoThroughTheRecordingFileAndReadBackAsTheLinesAFactPrints() {
        val rig = Rig(watch = watched())
        rig.open(get)
        rig.frames()
        rig.feed(headers(1, END_STREAM, status200))
        val file = recorder.recording().encodeFacts(BufferFactory.managed())
        val read = RecordingFile.read(file, BufferFactory.managed())
        assertIs<ReadBack.ForReading>(read)
        assertTrue(read.lines.any { "H2StreamOpened" in it }, read.lines.toString())
        assertTrue(read.lines.any { "H2StreamEnded" in it }, read.lines.toString())
        assertTrue(read.lines.none { "needle" in it || "pencil" in it }, "no secret in the file")
    }
}
