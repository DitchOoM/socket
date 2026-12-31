@file:OptIn(com.ditchoom.transport.InternalSocketApi::class)

package com.ditchoom.http.h2.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.writeText
import com.ditchoom.http.FieldList
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.Method
import com.ditchoom.http.NotProcessed
import com.ditchoom.http.Origin
import com.ditchoom.http.RequestHead
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.h2.H2Code
import com.ditchoom.http.h2.H2StreamCode
import com.ditchoom.io.write
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.FieldName
import com.ditchoom.sansio.LinkInfo
import com.ditchoom.sansio.testkit.MachineHarness
import com.ditchoom.sansio.testkit.VirtualClock
import com.ditchoom.sansio.testkit.VirtualTransport
import com.ditchoom.testkit.ownerOnTheTest
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.ShutdownReport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/**
 * Every way an HTTP/2 client stream can end while its caller writes the request: the write always answers (a piece lent is given back),
 * on virtual time, in a forced order. A stream whose peer answered whole and then reset it is the one the first review found hanging.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class Http2HangTest {
    private class Rig(
        val owner: ConnectionScope,
        val link: MachineHarness,
        val peer: Http2Peer,
        val connection: Http2Connection,
    )

    private val example = Origin.Https("example.test")

    private fun <T> Outcome<T, Failure>.failure(): Failure = fold({ fail("expected a failure, was Ok") }, { it })

    private suspend fun TestScope.connected(vararg hello: Pair<Int, Long>): Rig {
        val net = VirtualTransport(VirtualClock(), LinkInfo.ByteStream, 1 shl 20, BufferFactory.managed())
        val owner = ownerOnTheTest()
        val connecting = async { owner.connectHttp2(net, example, Http2Options.Default.withDispatcher(Dispatchers.Unconfined)) }
        runCurrent()
        val link = net.open()
        val peer = Http2Peer(link)
        peer.hello(*hello)
        val connection = connecting.await().fold({ it }, { fail("connect failed: $it") })
        return Rig(owner, link, peer, connection)
    }

    private fun post(
        path: String = "/upload",
        vararg fields: Pair<String, String>,
    ): RequestHead {
        val list = FieldList(BufferFactory.managed())
        for ((n, v) in fields) list.add(FieldName(n), v)
        return RequestHead(Method.Post, RequestTarget(path), HttpVersion.Http2, list)
    }

    /** A stream with a write waiting: the peer's window is zero, so the piece lent is taken by the lane and held there. */
    private suspend fun TestScope.waiting(
        rig: Rig,
        request: RequestHead = post(),
    ): Pair<Http2Exchange, kotlinx.coroutines.Deferred<Outcome<Unit, Failure>>> {
        val exchange = rig.connection.open(request).fold({ it }, { fail("open failed: $it") })
        rig.peer.frames()
        val writing = async { exchange.body.write { writeText("held back") } }
        runCurrent()
        assertFalse(writing.isCompleted, "the window is zero: the write waits")
        return exchange to writing
    }

    private suspend fun TestScope.theWriteAnswers(
        rig: Rig,
        writing: kotlinx.coroutines.Deferred<Outcome<Unit, Failure>>,
        what: String,
    ): Failure {
        rig.peer.frames()
        runCurrent()
        assertTrue(writing.isCompleted, "$what: the write answers, the piece it lent was given back")
        assertEquals(0L, testScheduler.currentTime, "$what: no time was spent")
        return writing.await().failure()
    }

    @Test
    fun aResetFromThePeerWithEveryCodeEndsAWaitingWriteWithThatReset() =
        runTest {
            for (code in 0..13) {
                val rig = connected(Http2Peer.SETTINGS_INITIAL_WINDOW_SIZE to 0L)
                val (_, writing) = waiting(rig)
                rig.peer.rst(1, code)
                val end = assertIs<End.PeerReset>(theWriteAnswers(rig, writing, "RST_STREAM($code)"))
                assertEquals(H2Code.decode(code.toLong()), end.code)
            }
        }

    @Test
    fun aResetWithNoErrorAfterAWholeResponseEndsAWaitingWrite() =
        runTest {
            val rig = connected(Http2Peer.SETTINGS_INITIAL_WINDOW_SIZE to 0L)
            val (_, writing) = waiting(rig)
            rig.peer.head(1, 200)
            rig.peer.data(1, "done", end = true)
            rig.peer.rst(1, 0)
            assertEquals(H2Code.NoError, assertIs<End.PeerReset>(theWriteAnswers(rig, writing, "answered whole, then NO_ERROR")).code)
        }

    @Test
    fun aGoAwayBelowTheStreamEndsAWaitingWrite() =
        runTest {
            val rig = connected(Http2Peer.SETTINGS_INITIAL_WINDOW_SIZE to 0L)
            val (_, writing) = waiting(rig)
            rig.peer.goAway(0, 0)
            assertEquals(H2Code.RefusedStream, assertIs<End.PeerReset>(theWriteAnswers(rig, writing, "GOAWAY")).code)
        }

    @Test
    fun aLinkThatEndedEndsAWaitingWrite() =
        runTest {
            val rig = connected(Http2Peer.SETTINGS_INITIAL_WINDOW_SIZE to 0L)
            val (_, writing) = waiting(rig)
            rig.peer.finish()
            theWriteAnswers(rig, writing, "the link ended")
        }

    @Test
    fun aCloseEndsAWaitingWrite() =
        runTest {
            val rig = connected(Http2Peer.SETTINGS_INITIAL_WINDOW_SIZE to 0L)
            val (_, writing) = waiting(rig)
            rig.connection.close(Shutdown.Immediate).let { }
            theWriteAnswers(rig, writing, "close")
        }

    @Test
    fun aResetOfOurOwnEndsAWaitingWrite() =
        runTest {
            val rig = connected(Http2Peer.SETTINGS_INITIAL_WINDOW_SIZE to 0L)
            val (exchange, writing) = waiting(rig)
            exchange.reset(H2StreamCode(H2Code.Cancel))
            assertEquals(H2Code.Cancel, assertIs<End.WeReset>(theWriteAnswers(rig, writing, "our reset")).code)
        }

    @Test
    fun aWriteThatCancelledItsScopeLeavesNothingWaiting() =
        runTest {
            val rig = connected(Http2Peer.SETTINGS_INITIAL_WINDOW_SIZE to 0L)
            val (exchange, writing) = waiting(rig)
            writing.cancel()
            runCurrent()
            assertTrue(writing.isCompleted)
            // Not a byte of it went, so the stream goes on, and what is written next is all the peer hears.
            assertEquals(emptyList(), rig.peer.frames().map { it.type })
            val next = async { exchange.body.write { writeText("next") } }
            runCurrent()
            rig.peer.windowUpdate(1, 100)
            val data = rig.peer.frames().single { it.type == Http2Peer.DATA }
            assertEquals("next".length, data.payload.size)
            assertEquals(Outcome.Ok, next.await())
        }

    @Test
    fun contentLongerThanItsContentLengthEndsTheWriteWithOurResetAndTheNextOneToo() =
        runTest {
            val rig = connected()
            val exchange = rig.connection.open(post("/upload", "content-length" to "3")).fold({ it }, { fail("open failed: $it") })
            rig.peer.frames()
            val writing = async { exchange.body.write { writeText("far too long") } }
            val end = assertIs<End.WeReset>(theWriteAnswers(rig, writing, "content too long"))
            assertEquals(H2Code.InternalError, end.code)
            assertEquals(H2Code.InternalError, assertIs<End.WeReset>(exchange.body.write { writeText("again") }.failure()).code)
            val reset = rig.peer.frames().single { it.type == Http2Peer.RST_STREAM }
            assertEquals(Http2Peer.INTERNAL_ERROR.toLong(), reset.code)
        }

    @Test
    fun aStreamThatWasResetOrAnsweredEarlyIsOverSoTheLaneDropsItFromItsList() =
        runTest {
            val rig = connected()
            val lanes = ArrayList<StreamLane>()
            repeat(40) { i ->
                val id = 2 * i + 1
                val exchange = rig.connection.open(post()).fold({ it }, { fail("open failed: $it") })
                lanes.add((exchange as CallHandle).lane)
                rig.peer.frames()
                if (i % 2 == 0) {
                    rig.peer.rst(id, 8)
                } else {
                    rig.peer.head(id, 200)
                    rig.peer.data(id, "x", end = true)
                    rig.peer.rst(id, 0)
                }
                rig.peer.frames()
                runCurrent()
            }
            // The lane keeps a stream in its list until the stream is over on both halves: all of these left the connection.
            assertTrue(lanes.all { it.isOver() }, "every stream that left the table is over, so the lane drops it")
        }

    @Test
    fun aResetWithNoErrorAfterAWholeResponseEndsTheUploadWithTheResetNotAHang() =
        runTest {
            val rig = connected()
            val exchange = rig.connection.open(post()).fold({ it }, { fail("open failed: $it") })
            rig.peer.frames()
            rig.peer.head(1, 200)
            rig.peer.data(1, "done", end = true)
            // Our own server answers in full, then stops the upload with RST_STREAM(NO_ERROR) (RFC 9113 section 8.1).
            rig.peer.rst(1, 0)
            runCurrent()
            val writing = async { exchange.body.write { writeText("late") } }
            runCurrent()
            assertTrue(writing.isCompleted, "the write answers: the stream left the table, so the piece lent for it was given back")
            val end = assertIs<End.PeerReset>(writing.await().failure())
            assertEquals(H2Code.NoError, end.code)
            assertEquals(0L, testScheduler.currentTime)
            exchange.reset(H2StreamCode(H2Code.Cancel))
        }

    /** The table: every way a stream ends while a write waits, one row each; the write answers a failure, at no cost in time. */
    @Test
    fun everyWayAStreamCanEndWhileAWriteWaitsAnswersTheWrite() =
        runTest {
            val ends =
                linkedMapOf<String, suspend (Rig, Http2Exchange) -> Unit>(
                    "answered whole, then NO_ERROR" to { r, _ ->
                        r.peer.head(1, 200)
                        r.peer.data(1, "done", end = true)
                        r.peer.rst(1, 0)
                    },
                    "GOAWAY below the stream" to { r, _ -> r.peer.goAway(0, 0) },
                    "link ended" to { r, _ -> r.peer.finish() },
                    "close" to { r, _ -> r.connection.close(Shutdown.Immediate).let { } },
                    "our reset" to { _, e -> e.reset(H2StreamCode(H2Code.Cancel)) },
                )
            for (code in 0..13) ends["peer RST_STREAM($code)"] = { r, _ -> r.peer.rst(1, code) }
            for ((name, end) in ends) {
                val rig = connected(Http2Peer.SETTINGS_INITIAL_WINDOW_SIZE to 0L)
                val (exchange, writing) = waiting(rig)
                end(rig, exchange)
                theWriteAnswers(rig, writing, name)
            }
        }

    @Test
    fun aRequestMadeAfterAGoAwayAndTheEndOfTheLinkIsNotProcessed() =
        runTest {
            val rig = connected()
            rig.peer.goAway(0, 0)
            rig.peer.finish()
            runCurrent()
            assertIs<NotProcessed>(rig.connection.send(post()).failure())
        }

    @Test
    fun aRequestMadeAfterTheEndOfTheLinkAloneIsNotProcessed() =
        runTest {
            val rig = connected()
            rig.peer.finish()
            runCurrent()
            assertIs<NotProcessed>(rig.connection.send(post()).failure())
        }

    @Test
    fun aRequestMadeAfterAGoAwayAndALostLinkIsNotProcessed() =
        runTest {
            val rig = connected()
            rig.peer.goAway(0, 0)
            rig.link.lose()
            runCurrent()
            assertIs<NotProcessed>(rig.connection.send(post()).failure())
        }

    @Test
    fun aRequestWaitingForAStreamPlaceWhenTheLinkIsLostIsNotProcessed() =
        runTest {
            val rig = connected(Http2Peer.SETTINGS_MAX_CONCURRENT_STREAMS to 1L)
            rig.connection.send(post()).fold({ it }, { fail("send failed: $it") })
            val waiting = async { rig.connection.send(post("/second")) }
            runCurrent()
            assertFalse(waiting.isCompleted, "the one place is taken: the second request waits for it")
            rig.link.lose()
            runCurrent()
            assertTrue(waiting.isCompleted, "the end of the link answers the waiting request")
            assertIs<NotProcessed>(waiting.await().failure())
        }

    // The peer's finish frees the one place (every stream is over, as the peer will not answer) before the lane is told the link ended: a request
    // waiting for that place must not be opened on a link that is half closed, written, and end as Lost ("it may have acted").
    @Test
    fun aRequestWaitingForAStreamPlaceWhenThePeerFinishesIsNotProcessed() =
        runTest {
            val rig = connected(Http2Peer.SETTINGS_MAX_CONCURRENT_STREAMS to 1L)
            rig.connection.send(post()).fold({ it }, { fail("send failed: $it") })
            val waiting = async { rig.connection.send(post("/second")) }
            runCurrent()
            assertFalse(waiting.isCompleted, "the one place is taken: the second request waits for it")
            rig.peer.frames()
            rig.peer.finish()
            runCurrent()
            assertTrue(waiting.isCompleted, "the peer's finish answers the waiting request")
            assertIs<NotProcessed>(waiting.await().failure())
            assertTrue(rig.peer.frames().none { it.type == 1 }, "no head of the second request was written")
        }

    // A graceful close that was cancelled while it waited for the last stream: its asking set the connection's "an end was asked" flag, which
    // keeps the pump's own end from finishing it. The connection must still leave its owner when the link ends.
    @Test
    fun aGracefulCloseCancelledWhileItWaitsStillLeavesTheOwnerWhenTheLinkEnds() =
        runTest {
            val rig = connected()
            rig.connection.send(post()).fold({ it }, { fail("send failed: $it") })
            rig.peer.frames()
            val closing = async { rig.connection.close(Shutdown.Graceful(30.seconds)) }
            runCurrent()
            assertFalse(closing.isCompleted, "a stream is in flight: the close waits for it")
            closing.cancel()
            runCurrent()
            assertFalse(rig.connection.core.leftItsOwner(), "the link is still up: the connection is still held")
            rig.peer.finish()
            runCurrent()
            assertTrue(rig.connection.core.leftItsOwner(), "the link ended: the connection left its owner")
        }

    @Test
    fun ofTwoClosesTheOneThatStaysHearsWhatWasLeftWhenTheOtherIsCancelled() =
        runTest {
            val rig = connected(Http2Peer.SETTINGS_INITIAL_WINDOW_SIZE to 0L)
            waiting(rig)
            val leaves = async { rig.connection.close(Shutdown.Graceful(30.seconds)) }
            val stays = async { rig.connection.close(Shutdown.Graceful(30.seconds)) }
            runCurrent()
            leaves.cancel()
            runCurrent()
            rig.link.lose()
            runCurrent()
            // The request that was cut is in the report of the close that waited.
            assertIs<ShutdownReport.Incomplete>(stays.await())
        }
}
