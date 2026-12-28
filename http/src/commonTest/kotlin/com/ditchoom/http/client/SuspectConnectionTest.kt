@file:OptIn(ExperimentalCoroutinesApi::class)

package com.ditchoom.http.client

import com.ditchoom.http.Method
import com.ditchoom.http.api.HttpResult
import com.ditchoom.http.client.ClientRig.Companion.A
import com.ditchoom.http.h2.client.Frame
import com.ditchoom.http.h2.client.Http2Peer
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.ProtocolAuthor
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
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * What a connection that went silent does to the calls that wait for it, and how often it is asked: held clock, scripted server.
 * (The first PING, and the calls that wait for the sign of life, are in [SilentConnectionTest].)
 */
class SuspectConnectionTest {
    private val url = "https://a.test/x"

    /** A connection that is not closed for being idle or old, so that minutes of nothing leave it where it is. */
    private val forever = PoolLimits.Default.withIdleFor(Duration.INFINITE).withLifetime(Lifetime.Unbounded)

    private fun TestScope.call(rig: ClientRig): Deferred<HttpResult<String>> =
        async { rig.http.get(url, Bodies.Text) }.also { runCurrent() }

    private fun TestScope.poll(
        rig: ClientRig,
        silence: Silence,
    ): Deferred<HttpResult<String>> =
        async { rig.http.send(HttpRequest.of(Method.Get, url).withSilence(silence), Bodies.Text) }.also { runCurrent() }

    /** A client with one connection that has answered a call, with the server's [settings]. */
    private suspend fun TestScope.used(
        rig: ClientRig,
        vararg settings: Pair<Int, Long>,
    ): Http2Peer {
        val first = call(rig)
        val peer = peer(rig, A, *settings)
        peer.head(1, end = true)
        runCurrent()
        first.await().success()
        peer.frames()
        return peer
    }

    /** One silent call on [peer] that gives up after 10 s, and the PING it leaves. */
    private suspend fun TestScope.suspect(
        rig: ClientRig,
        peer: Http2Peer,
    ): Frame {
        val silent = call(rig)
        pass(rig, 10.seconds)
        assertIs<HttpResult.NoResponse>(silent.await())
        return peer.wrote(Http2Peer.PING).single()
    }

    /** One call a minute on a path that answers nothing: how many ended without a response, and how many PINGs were sent. */
    private suspend fun TestScope.minutesOfNothing(
        rig: ClientRig,
        peer: Http2Peer,
        minutes: Int,
    ): Pair<Int, Int> {
        var lost = 0
        var pings = 0
        repeat(minutes) {
            val c = call(rig)
            pass(rig, 10.seconds)
            if (c.isCompleted && c.await() is HttpResult.NoResponse) lost++
            pings += peer.wrote(Http2Peer.PING).size
            pass(rig, 50.seconds)
        }
        return lost to pings
    }

    // ── the PING budget ───────────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun aPathThatDiesAfterAnAnsweredPingIsAskedAgainFiveMinutesAfterThePingAndNotBefore() =
        runTest {
            val rig = ClientRig()
            val peer = used(rig)
            peer.pong(suspect(rig, peer))
            runCurrent()
            val (lost, pings) = minutesOfNothing(rig, peer, 60)
            // The path is dead from the answered PING on: every call that is put on the connection ends without a response, until the
            // PING five minutes after the first one is not answered. Then the connection is given up and the calls dial.
            assertEquals(1, pings, "one PING after the five minutes, and none while the connection is suspect")
            assertEquals(6, lost, "the calls of the first five minutes after the PING, and the one whose PING was not answered")
            rig.cut()
        }

    @Test
    fun theSecondPingIsNotSentBeforeFiveMinutesAfterTheFirst() =
        runTest {
            val rig = ClientRig(settings = { it.withPool(forever) })
            val peer = used(rig)
            peer.pong(suspect(rig, peer))
            runCurrent()
            // A call that gives up 4 minutes after the PING: no new PING.
            pass(rig, 4.minutes)
            val early = call(rig)
            pass(rig, 10.seconds)
            assertIs<HttpResult.NoResponse>(early.await())
            assertTrue(peer.wrote(Http2Peer.PING).isEmpty(), "a server that counts PINGs allows one in five minutes")
            pass(rig, 1.minutes)
            val late = call(rig)
            pass(rig, 10.seconds)
            assertIs<HttpResult.NoResponse>(late.await())
            assertEquals(1, peer.wrote(Http2Peer.PING).size, "five minutes after the first")
            rig.cut()
        }

    @Test
    fun theSinglePingSpentBesideAQuietStreamDoesNotLeaveADeadPathCarryingCalls() =
        runTest {
            val rig = ClientRig()
            val peer = used(rig)
            val events = poll(rig, Silence.Off)
            pass(rig, 20.seconds)
            val typed = call(rig)
            pass(rig, 50.milliseconds)
            typed.cancelAndJoin()
            runCurrent()
            for (p in peer.wrote(Http2Peer.PING)) peer.pong(p)
            runCurrent()
            var lost = 0
            repeat(30) {
                val c = call(rig)
                pass(rig, 10.seconds)
                if (c.isCompleted && c.await() is HttpResult.NoResponse) lost++
                pass(rig, 50.seconds)
            }
            assertEquals(
                6,
                lost,
                "$lost of 30 calls in 30 minutes on a dead connection, the event stream still waits: ${!events.isCompleted}",
            )
            events.cancelAndJoin()
            rig.cut()
        }

    @Test
    fun theAskedPingGoesOutBeforeTheResetOfTheCallThatGaveUpInOneFlush() =
        runTest {
            val rig = ClientRig()
            val peer = used(rig)
            val silent = call(rig)
            pass(rig, 10.seconds)
            assertIs<HttpResult.NoResponse>(silent.await())
            val types = peer.frames().map { it.type }.filter { it == Http2Peer.PING || it == Http2Peer.RST_STREAM }
            assertEquals(
                listOf(Http2Peer.PING, Http2Peer.RST_STREAM),
                types,
                "a server that counts the open streams sees the PING with one open",
            )
            rig.cut()
        }

    // ── the order of the calls that wait ───────────────────────────────────────────────────────────────────────────

    @Test
    fun callsThatWaitedBeforeTheConnectionWasSuspectAreServedBeforeThoseThatCameWhileItWas() =
        runTest {
            val rig = ClientRig()
            val peer = used(rig, Http2Peer.SETTINGS_MAX_CONCURRENT_STREAMS to 1)
            val silent = call(rig)
            val w = poll(rig, Silence.Off)
            pass(rig, 10.seconds)
            assertIs<HttpResult.NoResponse>(silent.await())
            val ping = peer.wrote(Http2Peer.PING).single()
            val held = List(3) { poll(rig, Silence.Off) }
            val all = listOf(w) + held
            pass(rig, 300.milliseconds)
            peer.pong(ping)
            runCurrent()
            val order = ArrayList<Int>()
            repeat(4) {
                val heads = peer.wrote(Http2Peer.HEADERS)
                assertEquals(1, heads.size, "one stream at a time: $heads")
                peer.head(heads.single().stream, end = true)
                runCurrent()
                order.addAll(all.indices.filter { all[it].isCompleted && it !in order })
            }
            assertEquals(listOf(0, 1, 2, 3), order)
            assertEquals(1, rig.net(A).dials)
            rig.cut()
        }

    @Test
    fun callsBegunInTheInstantTheSilentCallGivesUpAreServedInTheOrderTheyCame() =
        runTest {
            val rig = ClientRig()
            val peer = used(rig, Http2Peer.SETTINGS_MAX_CONCURRENT_STREAMS to 1)
            val silent = call(rig)
            rig.clock.advance(10.seconds.inWholeNanoseconds)
            val same = List(3) { async { rig.http.send(HttpRequest.of(Method.Get, url).withSilence(Silence.Off), Bodies.Text) } }
            runCurrent()
            val first = peer.frames()
            val ping = first.filter { it.type == Http2Peer.PING }
            pass(rig, 300.milliseconds)
            for (p in ping) peer.pong(p)
            runCurrent()
            val order = ArrayList<Int>()
            var heads = first.filter { it.type == Http2Peer.HEADERS } + peer.wrote(Http2Peer.HEADERS)
            repeat(3) {
                if (heads.isEmpty()) return@repeat
                peer.head(heads.last().stream, end = true)
                runCurrent()
                order.addAll(same.indices.filter { same[it].isCompleted && it !in order })
                heads = peer.wrote(Http2Peer.HEADERS)
            }
            assertEquals(listOf(0, 1, 2), order)
            silent.cancelAndJoin()
            rig.cut()
        }

    // ── the time a suspect connection is waited for ──────────────────────────────────────────────────────────────

    @Test
    fun aSignOfLifeAfterTheWaitIsOverStillWinsOverTheDialBegunBesideTheConnection() =
        runTest {
            val rig = ClientRig()
            val peer = used(rig)
            val ping = suspect(rig, peer)
            val held = List(3) { call(rig) }
            pass(rig, 1.seconds)
            assertEquals(2, rig.net(A).dials, "the wait is over: a connection is dialled beside the suspect one")
            assertTrue(peer.frames().none { it.type == Http2Peer.GOAWAY }, "the suspect connection is not given up")
            pass(rig, 500.milliseconds)
            peer.pong(ping)
            runCurrent()
            val old = peer.frames()
            assertTrue(old.none { it.type == Http2Peer.GOAWAY }, "the connection that answered is kept: ${old.map { it.type }}")
            val heads = old.filter { it.type == Http2Peer.HEADERS }
            assertEquals(3, heads.size, "the calls go on the connection that answered")
            for (h in heads) peer.head(h.stream, end = true)
            runCurrent()
            for (c in held) c.await().success()
            rig.cut()
        }

    @Test
    fun aConnectionDialledBesideASuspectOneIsUsedWhenTheSuspectOneNeverAnswers() =
        runTest {
            val rig = ClientRig()
            val peer = used(rig)
            suspect(rig, peer)
            val held = List(2) { call(rig) }
            pass(rig, 1.seconds)
            val next = peer(rig, A)
            assertEquals(2, rig.net(A).dials)
            for (h in next.wrote(Http2Peer.HEADERS)) next.head(h.stream, end = true)
            runCurrent()
            for (c in held) c.await().success()
            assertTrue(peer.wrote(Http2Peer.HEADERS).isEmpty(), "nothing went on the connection that never answered")
            rig.cut()
        }

    @Test
    fun theWaitForASignOfLifeIsTwiceTheLastPingsRoundTripWhenThatIsLongerThanASecond() =
        runTest {
            val rig = ClientRig(settings = { it.withPool(forever) })
            val peer = used(rig)
            // A path whose round trip is 1.5 s: the first PING is answered after that long.
            val first = suspect(rig, peer)
            pass(rig, 1500.milliseconds)
            peer.pong(first)
            runCurrent()
            val call = call(rig)
            peer.head(peer.wrote(Http2Peer.HEADERS).single().stream, end = true)
            runCurrent()
            call.await().success()
            // Five minutes later it goes silent again: now 3 s are waited for the answer.
            pass(rig, 5.minutes)
            val silent = call(rig)
            pass(rig, 10.seconds)
            assertIs<HttpResult.NoResponse>(silent.await())
            val ping = peer.wrote(Http2Peer.PING).single()
            val held = call(rig)
            pass(rig, 2900.milliseconds)
            assertEquals(1, rig.net(A).dials, "a healthy path of 1.5 s round trip is waited for")
            pass(rig, 100.milliseconds)
            assertEquals(2, rig.net(A).dials)
            peer.pong(ping)
            runCurrent()
            held.cancelAndJoin()
            rig.cut()
        }

    // ── calls that only wait ──────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun callsThatEndWhileOnlyWaitingForAStreamAreWitnessesOfAServerThatOwesAnswers() =
        runTest {
            val rig = ClientRig()
            val peer = used(rig, Http2Peer.SETTINGS_MAX_CONCURRENT_STREAMS to 1)
            val events = poll(rig, Silence.Off)
            assertEquals(1, peer.wrote(Http2Peer.HEADERS).size)
            // The event stream owes an answer on a path that is dead; the only calls that end are those that waited for its stream.
            val waits = ArrayList<Deferred<HttpResult<String>>>()
            repeat(3) {
                val c = call(rig)
                waits.add(c)
                pass(rig, 60.seconds)
                c.cancelAndJoin()
            }
            assertTrue(peer.wrote(Http2Peer.PING).isNotEmpty(), "the server was owing for three minutes and was never asked")
            events.cancelAndJoin()
            rig.cut()
        }

    // ── the dial beside a suspect connection ───────────────────────────────────────────────────────────────────

    @OptIn(ProtocolAuthor::class)
    private object Unreachable : Failure {
        override val kind: FailureKind get() = FailureKind.noConnection
    }

    @Test
    fun whenTheDialBesideWinsTheSuspectConnectionIsEndedByItsGoodbyeAfterItsLateAnswerAndNoCoroutineIsLeft() =
        runTest {
            val rig = ClientRig()
            val old = used(rig)
            val ping = suspect(rig, old)
            val held = List(2) { call(rig) }
            pass(rig, 1.seconds)
            assertEquals(2, rig.net(A).dials)
            val fresh = peer(rig, A)
            for (h in fresh.wrote(Http2Peer.HEADERS)) fresh.head(h.stream, end = true)
            runCurrent()
            for (c in held) c.await().success()
            assertEquals(2, rig.net(A).dials, "the dial won: no third connection")
            assertTrue(old.frames().none { it.type == Http2Peer.GOAWAY }, "the suspect connection is not given up while it may answer")
            val before = rig.running()
            // A late answer: the connection is well, the place is the new one's, nothing runs on the old one: it says goodbye.
            old.pong(ping)
            runCurrent()
            assertTrue(old.frames().any { it.type == Http2Peer.GOAWAY }, "a connection that nobody can use is ended")
            assertTrue(before > 0, "the client's coroutines are counted")
            rig.cut()
            runCurrent()
            assertEquals(0, rig.running(), "nothing is left after the client ended")
        }

    @Test
    fun aDialBesideThatFindsNoNetworkLeavesThePlaceToTheSuspectConnectionAndItsLateAnswerPutsItBack() =
        runTest {
            val rig = ClientRig()
            val peer = used(rig)
            val ping = suspect(rig, peer)
            rig.servers[A] = Server.Refuses(Unreachable)
            val held = List(2) { call(rig) }
            pass(rig, 1.seconds)
            // The scripted network refuses at once: each of the two callers dialled once beside the suspect connection and was told why it failed.
            assertEquals(3, rig.offers.size, "the first connection and a failed dial for each caller")
            for (c in held) assertTrue(c.await() !is HttpResult.Success, "the callers are told the dial's failure")
            peer.pong(ping)
            runCurrent()
            val next = call(rig)
            assertEquals(3, rig.offers.size, "the connection that answered is used: no further dial")
            peer.head(peer.wrote(Http2Peer.HEADERS).single().stream, end = true)
            runCurrent()
            next.await().success()
            assertTrue(peer.frames().none { it.type == Http2Peer.GOAWAY })
            rig.cut()
            runCurrent()
            assertEquals(0, rig.running(), "nothing is left after the client ended")
        }

    @Test
    fun aLateAnswerDuringASecondDialBesideKeepsTheConnectionThatTheFirstDialLeftInItsPlace() =
        runTest {
            val rig = ClientRig()
            val peer = used(rig)
            val ping = suspect(rig, peer)
            rig.servers[A] = Server.Refuses(Unreachable)
            val refused = call(rig)
            pass(rig, 1.seconds)
            assertTrue(refused.await() !is HttpResult.Success, "the caller is told the dial's failure")
            // The network is back, and slow: the second dial beside the connection is under way as its answer comes.
            rig.servers[A] = Server.Http2
            val held = call(rig)
            pass(rig, 1.seconds)
            assertEquals(2, rig.net(A).dials, "the first connection and the dial under way")
            peer.pong(ping)
            runCurrent()
            val old = peer.frames()
            assertTrue(old.none { it.type == Http2Peer.GOAWAY }, "the connection that answered is kept: ${old.map { it.type }}")
            peer.head(old.single { it.type == Http2Peer.HEADERS }.stream, end = true)
            runCurrent()
            held.await().success()
            assertEquals(2, rig.net(A).dials, "no third connection")
            rig.cut()
            runCurrent()
            assertEquals(0, rig.running(), "nothing is left after the client ended")
        }
}
