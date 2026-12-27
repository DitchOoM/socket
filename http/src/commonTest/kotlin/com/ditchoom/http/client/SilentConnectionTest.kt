@file:OptIn(ExperimentalCoroutinesApi::class)

package com.ditchoom.http.client

import com.ditchoom.http.Method
import com.ditchoom.http.api.HttpResult
import com.ditchoom.http.client.ClientRig.Companion.A
import com.ditchoom.http.h2.client.Http2Peer
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A shared connection whose server stopped answering without closing it: the path is gone and no FIN will say so. A call that ends for
 * that silence asks the connection for a sign of life (PING), and until one comes no other call is put on it.
 */
class SilentConnectionTest {
    private val url = "https://a.test/x"

    private fun TestScope.call(rig: ClientRig): Deferred<HttpResult<String>> =
        async { rig.http.get(url, Bodies.Text) }.also { runCurrent() }

    /** A client with one connection that has answered a call, so nothing about it is new. */
    private suspend fun TestScope.used(rig: ClientRig): Http2Peer {
        val first = call(rig)
        val peer = peer(rig, A)
        peer.head(1, end = true)
        runCurrent()
        first.await().success()
        peer.frames()
        return peer
    }

    @Test
    fun afterASilentCallTheNextOneWaitsASecondForThePingAndThenGoesOnAnotherConnection() =
        runTest {
            val rig = ClientRig()
            val dark = used(rig)
            val silent = call(rig)
            pass(rig, 10.seconds)
            assertIs<HttpResult.NoResponse>(silent.await())
            val said = dark.frames().map { it.type }
            assertTrue(Http2Peer.RST_STREAM in said && Http2Peer.PING in said, "the call is reset and the server asked: $said")

            val next = call(rig)
            assertEquals(1, rig.net(A).dials, "a healthy server answers within a round trip: that is waited for")
            pass(rig, 999.milliseconds)
            assertEquals(1, rig.net(A).dials)
            pass(rig, 1.milliseconds)
            assertTrue(dark.wrote(Http2Peer.HEADERS).isEmpty(), "nothing is lent on a connection that may be dead")
            val alive = peer(rig, A)
            assertEquals(2, rig.net(A).dials)
            alive.head(1, end = true)
            runCurrent()
            next.await().success()
            rig.cut()
        }

    @Test
    fun aConnectionThatAnswersThePingIsLentAgain() =
        runTest {
            val rig = ClientRig()
            val peer = used(rig)
            val silent = call(rig)
            pass(rig, 10.seconds)
            assertIs<HttpResult.NoResponse>(silent.await())
            peer.pong(peer.wrote(Http2Peer.PING).single())
            runCurrent()

            val next = call(rig)
            assertEquals(listOf(5), peer.wrote(Http2Peer.HEADERS).map { it.stream }, "only that one call was slow")
            peer.head(5, end = true)
            runCurrent()
            next.await().success()
            assertEquals(1, rig.net(A).dials)
            rig.cut()
        }

    @Test
    fun aPingNobodyAnswersEndsTheConnectionAndTheCallsStillOnIt() =
        runTest {
            val rig = ClientRig(settings = { it.withSilence(Silence.Off) })
            val dark = used(rig)
            val waiting = call(rig)
            val left = async { rig.http.send(HttpRequest.of(Method.Get, url).withSilence(Silence.After.of(10.seconds)), Bodies.Text) }
            runCurrent()
            pass(rig, 10.seconds)
            assertIs<HttpResult.NoResponse>(left.await())
            assertEquals(1, dark.wrote(Http2Peer.PING).size)
            pass(rig, 9.seconds)
            assertTrue(!waiting.isCompleted, "9 s is within the PING's wait")
            rig.net(A).advance(1.seconds.inWholeNanoseconds)
            runCurrent()
            // The client's one retry of a GET whose connection ended under it (Resend): the call goes on, on a connection that answers.
            val alive = peer(rig, A)
            alive.head(1, end = true)
            runCurrent()
            waiting.await().success()
            rig.cut()
        }

    /** A connection to a server that allows one stream, which a call with no limit has; the one that waits for it is answered. */
    private suspend fun TestScope.taken(rig: ClientRig): Pair<Http2Peer, Deferred<HttpResult<String>>> {
        val first = call(rig)
        val peer = peer(rig, A, Http2Peer.SETTINGS_MAX_CONCURRENT_STREAMS to 1)
        peer.head(1, end = true)
        runCurrent()
        first.await().success()
        poll(rig, Silence.Off).let { }
        val waits = call(rig)
        assertEquals(1, peer.wrote(Http2Peer.HEADERS).size - 1, "one runs, the other waits")
        return peer to waits
    }

    @Test
    fun aDeadServerIsNoticedWhileACallOnlyWaitsForAStream() =
        runTest {
            val rig = ClientRig()
            val (dark, waits) = taken(rig)
            // Nothing but the connection's own timer moves it: no call gives up, and nobody asks for its output.
            rig.net(A).advance(10.seconds.inWholeNanoseconds)
            runCurrent()
            assertTrue(!waits.isCompleted, "it was never sent: the server's silence is not its end")
            assertEquals(1, rig.net(A).dials, "a server that lives answers within a second")
            rig.net(A).advance(1.seconds.inWholeNanoseconds)
            runCurrent()
            val alive = peer(rig, A)
            assertEquals(1, dark.wrote(Http2Peer.PING).size)
            assertEquals(2, rig.net(A).dials)
            alive.head(1, end = true)
            runCurrent()
            waits.await().success()
            rig.cut()
        }

    /** The last one of the line takes with it whom the connection would have asked for. */
    @Test
    fun aCallThatNoStreamCameForAsksWhetherTheServerIsThereAsItLeaves() =
        runTest {
            val rig = ClientRig()
            val first = call(rig)
            val dark = peer(rig, A, Http2Peer.SETTINGS_MAX_CONCURRENT_STREAMS to 1)
            dark.hello(Http2Peer.SETTINGS_MAX_CONCURRENT_STREAMS to 0)
            dark.head(1, end = true)
            runCurrent()
            first.await().success()
            val starved = call(rig)
            // The client's clock alone: the call is before the connection's own timer.
            pass(rig, 10.seconds)
            assertIs<HttpResult.NotSent>(starved.await())
            assertEquals(1, dark.wrote(Http2Peer.PING).size)
            val next = call(rig)
            pass(rig, 1.seconds)
            val alive = peer(rig, A)
            assertEquals(2, rig.net(A).dials)
            alive.head(1, end = true)
            runCurrent()
            next.await().success()
            rig.cut()
        }

    @Test
    fun aServerThatOnlyTakesItsTimeAnswersThePingAndTheCallWaitsOn() =
        runTest {
            val rig = ClientRig()
            val (slow, waits) = taken(rig)
            pass(rig, 10.seconds)
            slow.pong(slow.wrote(Http2Peer.PING).single())
            runCurrent()
            repeat(28) {
                rig.net(A).advance(10.seconds.inWholeNanoseconds)
                runCurrent()
            }
            assertTrue(slow.wrote(Http2Peer.PING).isEmpty(), "once in five minutes, or servers that count PINGs end the connection")
            assertTrue(!waits.isCompleted)
            slow.head(3, end = true)
            runCurrent()
            slow.head(5, end = true)
            runCurrent()
            waits.await().success()
            assertEquals(1, rig.net(A).dials)
            rig.cut()
        }

    @Test
    fun aServerThatStillSaysSomethingToOthersIsNotSuspected() =
        runTest {
            val rig = ClientRig()
            val peer = used(rig)
            val silent = call(rig)
            val download = call(rig)
            peer.head(5)
            repeat(3) {
                pass(rig, 3.seconds)
                peer.data(5, "x")
                runCurrent()
            }
            pass(rig, 1.seconds)
            assertIs<HttpResult.NoResponse>(silent.await())
            assertTrue(peer.wrote(Http2Peer.PING).isEmpty(), "one slow resource, and a connection that is plainly alive")
            peer.data(5, "x", end = true)
            runCurrent()
            download.await().success()
            call(rig).cancelAndJoin()
            assertEquals(1, rig.net(A).dials)
            rig.cut()
        }

    @Test
    fun callersWithDeadlinesShorterThanTheSilenceLimitLeaveADeadConnectionToo() =
        runTest {
            val rig = ClientRig()
            val dark = used(rig)
            var lent = 0
            repeat(10) {
                val call = call(rig)
                // The PING unanswered: from then on each call goes to a second server, which is as silent.
                lent += dark.wrote(Http2Peer.HEADERS).size
                pass(rig, 3.seconds)
                call.cancelAndJoin()
                runCurrent()
            }
            assertEquals(4, lent, "0, 3, 6 and 9 s: at 12 s nothing had been heard for longer than the limit")
            rig.cut()
        }

    @Test
    fun callersThatChangeTheirMindDoNotMakeTheServerAnswerPings() =
        runTest {
            val rig = ClientRig()
            val peer = used(rig)
            pass(rig, 20.seconds)
            repeat(20) {
                val call = call(rig)
                pass(rig, 50.milliseconds)
                call.cancelAndJoin()
                runCurrent()
            }
            assertTrue(peer.wrote(Http2Peer.PING).isEmpty(), "a second of typing ahead says nothing about the server")
            assertEquals(1, rig.net(A).dials)
            rig.cut()
        }

    private fun TestScope.poll(
        rig: ClientRig,
        silence: Silence,
    ): Deferred<HttpResult<String>> =
        async { rig.http.send(HttpRequest.of(Method.Get, url).withSilence(silence), Bodies.Text) }.also { runCurrent() }

    @Test
    fun aCallThatComesDuringThePingsRoundTripWaitsForItAndGoesOnTheSameConnection() =
        runTest {
            val rig = ClientRig()
            val peer = used(rig)
            val silent = call(rig)
            pass(rig, 10.seconds)
            assertIs<HttpResult.NoResponse>(silent.await())
            val ping = peer.wrote(Http2Peer.PING).single()
            val during = List(3) { call(rig) }
            pass(rig, 300.milliseconds)
            assertTrue(peer.frames().isEmpty(), "nothing goes on it before it answers")
            peer.pong(ping)
            runCurrent()
            val said = peer.frames()
            assertTrue(said.none { it.type == Http2Peer.GOAWAY }, "it answered: it is kept")
            assertEquals(listOf(5, 7, 9), said.filter { it.type == Http2Peer.HEADERS }.map { it.stream })
            for (stream in listOf(5, 7, 9)) peer.head(stream, end = true)
            runCurrent()
            for (call in during) call.await().success()
            assertEquals(1, rig.net(A).dials)
            rig.cut()
        }

    @Test
    fun aCallThatComesWhenThePingWasOutForLongDoesNotWaitAtAll() =
        runTest {
            val rig = ClientRig()
            val dark = used(rig)
            val silent = call(rig)
            pass(rig, 10.seconds)
            assertIs<HttpResult.NoResponse>(silent.await())
            dark.frames()
            pass(rig, 5.seconds)
            val next = call(rig)
            assertEquals(2, rig.net(A).dials)
            assertTrue(dark.wrote(Http2Peer.HEADERS).isEmpty())
            next.cancelAndJoin()
            rig.cut()
        }

    @Test
    fun aLateAnswerWithNobodyWaitingKeepsTheConnection() =
        runTest {
            val rig = ClientRig()
            val peer = used(rig)
            val silent = call(rig)
            pass(rig, 10.seconds)
            assertIs<HttpResult.NoResponse>(silent.await())
            pass(rig, 4.seconds)
            peer.pong(peer.wrote(Http2Peer.PING).single())
            runCurrent()
            val next = call(rig)
            assertEquals(1, rig.net(A).dials)
            next.cancelAndJoin()
            rig.cut()
        }

    /** Servers count PINGs with no HEADERS or DATA of theirs between and end the connection for a few (ENHANCE_YOUR_CALM). */
    @Test
    fun noSecondPingUntilTheServerHasSentAHeadOrContent() =
        runTest {
            val rig = ClientRig()
            val peer = used(rig)
            var pings = 0

            fun heldPoll(): Deferred<HttpResult<String>> = poll(rig, Silence.After.of(30.seconds))

            suspend fun givesUp(held: Deferred<HttpResult<String>>) {
                pass(rig, 30.seconds)
                assertIs<HttpResult.NoResponse>(held.await())
                val asked = peer.wrote(Http2Peer.PING)
                pings += asked.size
                for (ping in asked) peer.pong(ping)
                runCurrent()
            }
            repeat(3) { givesUp(heldPoll()) }
            assertEquals(1, pings, "in 90 s without a frame of a response")
            val answered = call(rig)
            peer.head(peer.wrote(Http2Peer.HEADERS).last().stream, end = true)
            runCurrent()
            answered.await().success()
            givesUp(heldPoll())
            assertEquals(2, pings, "it answered a call since: it may be asked again")
            assertEquals(1, rig.net(A).dials)
            rig.cut()
        }

    @Test
    fun aDroppedCallBesideAQuietStreamCostsAPingAtMostAndNoDial() =
        runTest {
            val rig = ClientRig()
            val peer = used(rig)
            val events = poll(rig, Silence.Off)
            pass(rig, 20.seconds)
            repeat(5) {
                val typed = call(rig)
                pass(rig, 50.milliseconds)
                typed.cancelAndJoin()
                runCurrent()
            }
            val pings = peer.wrote(Http2Peer.PING)
            assertTrue(pings.size <= 1, "${pings.size} PINGs")
            val next = call(rig)
            for (ping in pings) peer.pong(ping)
            runCurrent()
            assertEquals(1, peer.wrote(Http2Peer.HEADERS).size, "the next call is on the same connection")
            assertEquals(1, rig.net(A).dials)
            next.cancelAndJoin()
            events.cancelAndJoin()
            rig.cut()
        }

    @Test
    fun timeInWhichTheServerOwesNothingIsNotItsSilence() =
        runTest {
            val rig = ClientRig()
            val peer = used(rig)
            repeat(5) {
                val dropped = call(rig)
                pass(rig, 50.milliseconds)
                dropped.cancelAndJoin()
                runCurrent()
                pass(rig, 15.seconds)
            }
            assertTrue(peer.wrote(Http2Peer.PING).isEmpty(), "it owed an answer for a quarter of a second")
            assertEquals(1, rig.net(A).dials)
            rig.cut()
        }

    /** A client with one connection of one stream: a silent call runs, and one waits for its stream. */
    private suspend fun TestScope.oneStream(
        rig: ClientRig,
        test: suspend (peer: Http2Peer, waiting: Deferred<HttpResult<String>>) -> Unit,
    ) {
        val first = call(rig)
        val peer = peer(rig, A, Http2Peer.SETTINGS_MAX_CONCURRENT_STREAMS to 1)
        peer.head(1, end = true)
        runCurrent()
        first.await().success()
        peer.frames()
        val silent = call(rig)
        val waiting = poll(rig, Silence.Off)
        assertEquals(listOf(3), peer.wrote(Http2Peer.HEADERS).map { it.stream })
        pass(rig, 10.seconds)
        assertIs<HttpResult.NoResponse>(silent.await())
        test(peer, waiting)
        rig.cut()
    }

    @Test
    fun aCallWaitingForAStreamStaysOffASuspectConnectionAndMovesToAnother() =
        runTest {
            val rig = ClientRig()
            oneStream(rig) { dark, waiting ->
                assertTrue(dark.frames().none { it.type == Http2Peer.HEADERS }, "its stream came free, its connection may be dead")
                rig.net(A).advance(1.seconds.inWholeNanoseconds)
                runCurrent()
                assertTrue(dark.wrote(Http2Peer.HEADERS).isEmpty())
                val alive = peer(rig, A)
                alive.head(1, end = true)
                runCurrent()
                waiting.await().success()
            }
        }

    @Test
    fun aCallWaitingForAStreamGoesOnWhenThePingIsAnswered() =
        runTest {
            val rig = ClientRig()
            oneStream(rig) { peer, waiting ->
                peer.pong(peer.frames().single { it.type == Http2Peer.PING })
                runCurrent()
                assertEquals(listOf(5), peer.wrote(Http2Peer.HEADERS).map { it.stream })
                peer.head(5, end = true)
                runCurrent()
                waiting.await().success()
                assertEquals(1, rig.net(A).dials)
            }
        }

    /** The path died under an upload: the socket takes no more octets, so the PING itself cannot leave. */
    @Test
    fun aPingThatCannotBeWrittenEndsTheConnectionAsOneNobodyAnswers() =
        runTest {
            val rig = ClientRig(settings = { it.withResend(Resend.Never) })
            val first = call(rig)
            val link = rig.link(A)
            val peer = Http2Peer(link).also { it.hello() }
            runCurrent()
            peer.head(1, end = true)
            runCurrent()
            first.await().success()
            val events = poll(rig, Silence.Off)
            val silent = call(rig)
            peer.frames()
            link.room(0)
            pass(rig, 10.seconds)
            assertIs<HttpResult.NoResponse>(silent.await())
            rig.net(A).advance(9.seconds.inWholeNanoseconds)
            runCurrent()
            assertTrue(!events.isCompleted)
            rig.net(A).advance(1.seconds.inWholeNanoseconds)
            runCurrent()
            assertIs<HttpResult.NoResponse>(events.await())
            rig.cut()
        }
}
