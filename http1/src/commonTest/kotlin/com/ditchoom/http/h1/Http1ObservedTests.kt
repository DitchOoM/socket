package com.ditchoom.http.h1

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.managed
import com.ditchoom.http.HttpWatch
import com.ditchoom.http.MessageContent
import com.ditchoom.http.Method
import com.ditchoom.http.h1.testkit.requestHead
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.LossKind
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
import com.ditchoom.sansio.testkit.MachineHarness
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * What an HTTP/1.1 connection tells its observer, each fact forced on the scripted link: the order they come in and the fields they
 * carry, and that a cut response is told apart from a whole one. The same body runs on every platform.
 */
class Http1ObservedTests {
    private val recorder = Recorder(1.MiB, WhenFull.DropOldest)
    private val link = Where.Link("h1#1")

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

    private val ends = ArrayList<End>()
    private val events =
        object : com.ditchoom.http.ResponseEvents<ReceivedResponse> {
            override fun head(response: ReceivedResponse) = Unit

            override fun piece(content: com.ditchoom.buffer.pool.ByteSegments) = content.close()

            override fun ended(
                end: End,
                trailers: com.ditchoom.sansio.Fields,
            ) {
                ends += end
            }
        }

    private fun rig(watch: HttpWatch = watched()): Pair<H1Client, MachineHarness> {
        val client = H1Client(H1Settings.Default, testMemory, watch)
        val h = MachineHarness(client)
        h.room(Int.MAX_VALUE)
        return client to h
    }

    private fun told() = recorder.recording().of(Http1).map { it.fact }

    private inline fun <reified T : Http1Observed> List<Http1Observed>.one(): T = filterIsInstance<T>().single()

    private fun get(vararg more: Pair<String, String>) = requestHead(Method.Get, "/things?token=needle", "Host" to "h", *more)

    @Test
    fun withNoObserverNothingIsToldAndTheExchangeStillEnds() {
        val (client, h) = rig(HttpWatch.Off)
        client.send(get(), MessageContent.None, events)
        h.flush()
        h.feed("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nhi")
        assertIs<End.PeerFinished>(ends.single())
        assertEquals(0, recorder.recording().all.size)
    }

    @Test
    fun aWholeExchangeIsToldRequestResponseEndAndKeepsTheConnectionWithoutSecrets() {
        val (client, h) = rig()
        client.send(get("Authorization" to "pencil"), MessageContent.None, events)
        h.flush()
        h.feed("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nhi")
        val facts = told()
        assertEquals(listOf("H1RequestSent", "H1Responded", "H1ExchangeEnded"), facts.map { it::class.simpleName })
        val sent = facts[0] as H1RequestSent
        assertEquals(link, sent.at)
        assertTrue("GET" in sent.toString() && "/things" in sent.toString(), sent.toString())
        assertTrue("needle" !in sent.toString() && "pencil" !in sent.toString(), "no query or header value in $sent")
        val responded = facts[1] as H1Responded
        assertEquals(200, responded.status)
        assertEquals(H1Framing.Length, responded.framing)
        assertEquals(H1Persistence.KeepAlive, responded.persistence)
        val ended = facts[2] as H1ExchangeEnded
        assertEquals(H1Outcome.Whole, ended.outcome)
        assertEquals(H1Then.Reusable, ended.then)
        assertEquals(Level.Info, ended.level)
    }

    @Test
    fun aResponseThatAsksCloseTellsWhyTheConnectionIsNotReused() {
        val (client, h) = rig()
        client.send(get(), MessageContent.None, events)
        h.flush()
        h.feed("HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Length: 2\r\n\r\nhi")
        val ended = told().one<H1ExchangeEnded>()
        assertEquals(H1Then.Closing(H1CloseReason.ResponseAsked), ended.then)
        assertEquals(H1Persistence.Close, told().one<H1Responded>().persistence)
    }

    @Test
    fun aRequestThatAsksCloseTellsItToo() {
        val (client, h) = rig()
        client.send(get("Connection" to "close"), MessageContent.None, events)
        h.flush()
        h.feed("HTTP/1.1 204 No Content\r\n\r\n")
        assertEquals(H1Then.Closing(H1CloseReason.RequestAsked), told().one<H1ExchangeEnded>().then)
        assertEquals(H1Framing.None, told().one<H1Responded>().framing)
    }

    @Test
    fun aBodyCutShortOfItsLengthIsToldAsCutNeverAsWhole() {
        val (client, h) = rig()
        client.send(get(), MessageContent.None, events)
        h.flush()
        h.feed("HTTP/1.1 200 OK\r\nContent-Length: 10\r\n\r\nabc")
        h.finish()
        val ended = told().one<H1ExchangeEnded>()
        val cut = assertIs<H1Outcome.Cut>(ended.outcome)
        val truncated = assertIs<End.Truncated>(cut.end)
        assertEquals(Level.Warning, ended.level)
        assertTrue(truncated.toString().isNotEmpty())
        assertEquals(H1Then.Closing(H1CloseReason.Failed), ended.then)
        assertTrue(told().one<H1Refused>().level == Level.Problem)
    }

    @Test
    fun aChunkedBodyCutBeforeItsLastChunkIsToldAsCut() {
        val (client, h) = rig()
        client.send(get(), MessageContent.None, events)
        h.flush()
        h.feed("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n3\r\nabc\r\n")
        h.finish()
        assertIs<H1Outcome.Cut>(told().one<H1ExchangeEnded>().outcome)
    }

    @Test
    fun aBodyThatRunsUntilTheServerClosesIsToldAsWholeOnlyByClose() {
        val (client, h) = rig()
        client.send(get(), MessageContent.None, events)
        h.flush()
        h.feed("HTTP/1.1 200 OK\r\nConnection: close\r\n\r\nabc")
        h.finish()
        val ended = told().one<H1ExchangeEnded>()
        assertEquals(H1Outcome.WholeByClose, ended.outcome)
        assertEquals(Level.Warning, ended.level, "a cut body looks the same: the fact says so")
        assertEquals(H1Framing.UntilClose, told().one<H1Responded>().framing)
        assertIs<End.PeerFinished>(ends.single())
    }

    /** Only the server's finish ends a body that runs until the close: any other end of the link is where it was cut. */
    @Test
    fun aBodyThatRunsUntilTheServerClosesIsCutByAnyOtherEndOfTheLink() {
        for (end in listOf(End.PeerReset(EndCode.None), End.Lost(LossKind.PeerUnanswered), End.Lost(LossKind.EndUnconfirmed))) {
            val (client, h) = rig()
            client.send(get(), MessageContent.None, events)
            h.flush()
            h.feed("HTTP/1.1 200 OK\r\n\r\nabc")
            h.end(end)
            assertIs<H1Outcome.Cut>(told().filterIsInstance<H1ExchangeEnded>().last().outcome)
            assertEquals(end, ends.last())
        }
    }

    @Test
    fun aRuleThePeerBrokeIsToldAsRefusedBeforeTheExchangeEnds() {
        val (client, h) = rig()
        client.send(get(), MessageContent.None, events)
        h.flush()
        h.feed("this is not http\r\n\r\n")
        val facts = told()
        val refused = facts.one<H1Refused>()
        assertEquals(Level.Problem, refused.level)
        assertTrue(facts.indexOf(refused) < facts.indexOf(facts.one<H1ExchangeEnded>()))
    }

    @Test
    fun anInterimResponseIsToldAtDebugBeforeTheFinalOne() {
        val (client, h) = rig()
        client.send(get(), MessageContent.None, events)
        h.flush()
        h.feed("HTTP/1.1 102 Processing\r\n\r\nHTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n")
        val facts = told()
        val interim = facts.one<H1Interim>()
        assertEquals(102, interim.status)
        assertEquals(Level.Debug, interim.level)
        assertTrue(facts.indexOf(interim) < facts.indexOf(facts.one<H1Responded>()))
    }

    @Test
    fun aCloseAskedWhileAnExchangeRunsTellsItWaitsForTheExchange() {
        val (client, h) = rig()
        client.send(get(), MessageContent.None, events)
        h.flush()
        client.close()
        val asked = told().one<H1CloseAsked>()
        assertEquals(CloseAsker.App, asked.by)
        assertEquals(CloseWaits.ExchangeInFlight, asked.waits)
        h.feed("HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n")
        assertEquals(H1Then.Closing(H1CloseReason.RequestAsked), told().one<H1ExchangeEnded>().then)
    }

    @Test
    fun aCloseAskedOnAnIdleConnectionWaitsForNothingAndIsToldOnce() {
        val (client, _) = rig()
        client.close()
        client.close()
        assertEquals(CloseWaits.Nothing, told().one<H1CloseAsked>().waits)
    }

    @Test
    fun theFactsGoThroughTheRecordingFileWithoutAnySecret() {
        val (client, h) = rig()
        client.send(get("Authorization" to "pencil"), MessageContent.None, events)
        h.flush()
        h.feed("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nhi")
        val file = recorder.recording().encodeFacts(BufferFactory.managed())
        val read = RecordingFile.read(file, BufferFactory.managed())
        assertIs<ReadBack.ForReading>(read)
        assertTrue(read.lines.any { "H1RequestSent" in it }, read.lines.toString())
        assertTrue(read.lines.any { "H1ExchangeEnded" in it && "Whole" in it }, read.lines.toString())
        assertTrue(read.lines.none { "needle" in it || "pencil" in it }, "no secret in the file")
    }
}
