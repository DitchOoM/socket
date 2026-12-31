@file:OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.buffer.bytes
import com.ditchoom.io.Clocks
import com.ditchoom.io.readEach
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.LossKind
import com.ditchoom.outcome.ProtocolAuthor
import com.ditchoom.outcome.orReturn
import com.ditchoom.sansio.AllLayers
import com.ditchoom.sansio.Disclosure
import com.ditchoom.sansio.DrainStart
import com.ditchoom.sansio.Driven
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Inlet
import com.ditchoom.sansio.Joined
import com.ditchoom.sansio.Level
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.LinkAttempt
import com.ditchoom.sansio.LinkTurn
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.MachineFactory
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Next
import com.ditchoom.sansio.Observed
import com.ditchoom.sansio.Observer
import com.ditchoom.sansio.ObserverLane
import com.ditchoom.sansio.Outlet
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.ReconnectDecide
import com.ditchoom.sansio.ReconnectDecision
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.SessionClosed
import com.ditchoom.sansio.Transport
import com.ditchoom.sansio.Want
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.Where
import com.ditchoom.sansio.testkit.VirtualClock
import com.ditchoom.sansio.testkit.VirtualTransport
import com.ditchoom.testkit.net.FakeNetwork
import com.ditchoom.testkit.net.transport
import com.ditchoom.transport.ConnectFailed
import com.ditchoom.transport.Connected
import com.ditchoom.transport.Ended
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** A session over `TcpConnection.transport(...)` is a link its observer is told about, as a dialled connection is. */
class SessionLinkFactsTests {
    /** A protocol that says nothing and reads what comes. */
    private class Quiet : Machine {
        override fun onBytes(
            input: Inlet,
            mark: Mark,
            now: Nanos,
        ): Want = Want.atLeast(1.bytes)

        override fun onFlush(
            out: Outlet,
            now: Nanos,
        ): Next = Next.Idle

        override fun onEnd(
            end: Failure,
            now: Nanos,
        ) = Unit
    }

    private val quiet =
        object : MachineFactory {
            override fun machine(
                session: Session,
                link: LinkAttempt,
            ): Machine = Quiet()

            override fun verdict(end: Failure): Failure = end
        }

    @Test
    fun aSessionOverASocketTransportTellsItsConnectAndItsEnd() =
        runTest {
            val net = FakeNetwork(this)
            val events = Channel<Observed>(Channel.UNLIMITED)
            val server = net.bindLoopback(0).orReturn { fail("not bound: $it") }
            try {
                coroutineScope {
                    val serving = launch { server.serve { readEach { } } }
                    val config = TransportConfig.Default.observe(AllLayers.Info, Observer { events.trySend(it) })
                    val session = Session(quiet, Limits.Default, Reconnect.Never)
                    launch { session.runOn(net.transport(Dial(LOOPBACK, server.port), ClientTls.Plaintext, config = config)) }
                    val told = ArrayList<Observed>()
                    withTimeout(5.seconds) {
                        while (told.none { it is Connected }) told += events.receive()
                    }
                    assertTrue(told.any { it is Connected }, "$told")
                    session.close(1.seconds, com.ditchoom.outcome.EndCode.None)
                    withTimeout(5.seconds) {
                        while (told.none { it is Ended }) told += events.receive()
                    }
                    assertEquals(1, told.count { it is Ended }, "$told")
                    serving.cancel()
                }
            } finally {
                server.stopAccepting()
            }
        }

    // ── every ending, on a virtual transport and a virtual clock, in common code ─────────────────────────────────────

    /** A [VirtualTransport] whose dials are told to [watch] as a socket transport's are. */
    private class Told(
        val inner: VirtualTransport,
        val watch: Watch,
    ) : Transport by inner {
        override fun link(session: Driven): LinkTurn = SocketLinkTurn.of(this, watch, Clocks.System, "virtual", session)
    }

    private class Observation {
        val told = ArrayList<Observed>()
        val lanes = ArrayList<ObserverLane>()
        val watch: Watch = Watch.of(Observer { told += it }, DrainStart { it.drain() })

        /** What was told, one short word each: `Joined`, `Connected`, `Ended(PeerFinished)`, `ConnectFailed(Refused)`. */
        fun words(): List<String> =
            told.map {
                when (it) {
                    is Joined -> "Joined"
                    is Connected -> "Connected"
                    is Ended -> "Ended(${it.end})"
                    is ConnectFailed -> "ConnectFailed(${it.failure})"
                    else -> "$it"
                }
            }

        fun links(): List<String> = told.map { it.at.toString() }.distinct()
    }

    @OptIn(ProtocolAuthor::class)
    private object Refused : Failure {
        override val kind: FailureKind get() = FailureKind.noConnection

        override fun toString(): String = "Refused"
    }

    private val clock = VirtualClock()
    private val virtual = VirtualTransport(clock)
    private val seen = Observation()
    private val transport = Told(virtual, seen.watch)

    private fun start(
        session: Session,
        on: Transport = transport,
    ): Started {
        val over = Started()
        suspend { session.runOn(on) }.startCoroutine(Continuation(EmptyCoroutineContext) { over.result = it })
        return over
    }

    private class Started {
        var result: Result<SessionClosed>? = null
    }

    private fun never() = Session(quiet, Limits.Default, Reconnect.Never)

    private fun everySecond() =
        Session(
            quiet,
            Limits.Default,
            Reconnect.with(
                ReconnectDecide { end, _, now ->
                    if (end == End.WeFinished) ReconnectDecision.GiveUp else ReconnectDecision.retryAt(Nanos(now.raw + SECOND))
                },
            ),
        )

    private fun sessionOver(over: Started) = assertTrue(over.result != null, "the session is still running")

    private fun joinedTo(
        words: List<String>,
        links: Int,
    ) = assertEquals(links, words.count { it == "Joined" }, "$words")

    @Test
    fun aPeerThatClosesLeavesOneStartAndOneEnd() {
        val session = never()
        val over = start(session)
        val link = virtual.open()
        link.end(End.PeerFinished)
        sessionOver(over)
        assertEquals(listOf("Joined", "Connected", "Ended(${End.PeerFinished})"), seen.words(), "${seen.told}")
        assertEquals(listOf(session.driven.at.toString(), seen.told[1].at.toString()), seen.links())
        assertEquals(Where.Link::class, seen.told[1].at::class)
        assertEquals(seen.told[1].at, (seen.told[0] as Joined).on, "the session is joined to the link that opened")
        assertEquals(seen.told[1].at, seen.told[2].at, "one link, one name")
    }

    @Test
    fun ourCloseLeavesOneStartAndOneEnd() {
        val session = never()
        val over = start(session)
        val link = virtual.open()
        session.close(Duration.ZERO, EndCode.None)
        link.flush()
        sessionOver(over)
        val words = seen.words()
        assertEquals(listOf("Joined", "Connected"), words.take(2), "$words")
        assertEquals(3, words.size, "$words")
        assertTrue(words[2].startsWith("Ended("), "$words")
        assertTrue((seen.told[2] as Ended).end is End.ByUs, "${seen.told[2]}")
    }

    @Test
    fun aLostLinkLeavesOneStartAndOneEndAtWarning() {
        val session = never()
        val over = start(session)
        virtual.open().lose()
        sessionOver(over)
        assertEquals(listOf("Joined", "Connected", "Ended(${End.Lost(LossKind.Other)})"), seen.words())
        assertEquals(Level.Warning, seen.told[2].level)
    }

    @Test
    fun aFailureOfOursLeavesOneStartAndOneEndAtProblem() {
        val session = never()
        val over = start(session)
        virtual.open().end(End.Threw(IllegalStateException("handler bug")))
        sessionOver(over)
        assertEquals(3, seen.told.size, "${seen.told}")
        assertEquals(Level.Problem, seen.told[2].level)
        assertTrue("handler bug" in Disclosure.Everything.print(seen.told[2] as Ended), "a simulation shows the message")
    }

    @Test
    fun aDialThatFailedIsOneConnectFailedAndNoEnd() {
        val session = never()
        val over = start(session)
        virtual.refuse(Refused)
        sessionOver(over)
        assertEquals(listOf("Joined", "ConnectFailed(Refused)"), seen.words())
        assertEquals(Level.Warning, seen.told[1].level)
    }

    @Test
    fun aCancelledDialIsOneConnectFailedAtInfo() =
        runTest {
            val session = never()
            val gate = CancellableDial(virtual, seen.watch)
            val job = launch(start = CoroutineStart.UNDISPATCHED) { session.runOn(gate) }
            job.cancelAndJoin()
            assertEquals(listOf("Joined", "ConnectFailed(${End.WeFinished})"), seen.words())
            assertEquals(Level.Info, seen.told[1].level)
        }

    @Test
    fun aCancelledLinkIsOneStartAndOneEnd() =
        runTest {
            val session = never()
            val gate = CancellableDial(virtual, seen.watch)
            val job = launch(start = CoroutineStart.UNDISPATCHED) { session.runOn(gate) }
            virtual.open()
            job.cancelAndJoin()
            assertEquals(listOf("Joined", "Connected", "Ended(${End.WeFinished})"), seen.words())
        }

    /** A transport whose dial gives way to a cancellation, as a socket's does. */
    private class CancellableDial(
        val inner: VirtualTransport,
        val watch: Watch,
    ) : Transport by inner {
        override fun link(session: Driven): LinkTurn = SocketLinkTurn.of(this, watch, Clocks.System, "virtual", session)

        override suspend fun run(session: Driven): Failure {
            val dial = CoroutineScope(Dispatchers.Unconfined).async(start = CoroutineStart.UNDISPATCHED) { inner.run(session) }
            return dial.await()
        }
    }

    @Test
    fun everyDialOfAReconnectingSessionIsItsOwnLinkJoinedAgain() {
        val session = everySecond()
        val over = start(session)
        virtual.open().lose()
        virtual.advance(SECOND)
        virtual.refuse(Refused)
        virtual.advance(SECOND)
        virtual.open()
        assertFalse(over.result != null)
        session.close(Duration.ZERO, EndCode.None)
        virtual.link.flush()
        val words = seen.words().map { if (it.startsWith("Ended(")) "Ended" else it.substringBefore('(') }
        assertEquals(
            listOf("Joined", "Connected", "Ended", "Joined", "ConnectFailed", "Joined", "Connected", "Ended"),
            words,
            "${seen.told}",
        )
        for (fact in seen.told) println("SESSION-LINES " + Disclosure.Everything.print(fact as com.ditchoom.sansio.Fact))
        val joins = seen.told.filterIsInstance<Joined>()
        assertEquals(3, joins.map { it.on }.distinct().size, "each dial is its own link")
        assertEquals(1, joins.map { it.at }.distinct().size, "all of them are the one session")
        for ((joined, started) in joins.zip(seen.told.filter { it is Connected || it is ConnectFailed })) {
            assertEquals(joined.on, started.at, "a start names the link its Joined named")
        }
    }

    @Test
    fun nothingInstalledTellsNothingAndAllocatesNoTurn() {
        val quiet = Told(virtual, Watch.Off)
        val session = never()
        val over = start(session, quiet)
        assertSame(LinkTurn.None, session.driven.turn, "between dials the session holds no turn")
        assertSame(LinkTurn.None, quiet.link(session.driven))
        virtual.open().lose()
        sessionOver(over)
        assertEquals(emptyList(), seen.told)
    }

    @Test
    fun anObserverThatThrowsCannotBreakTheSession() {
        val throwing = Observer { throw IllegalStateException("observer bug") }
        val starts = ArrayList<ObserverLane>()
        val watch = Watch.of(throwing, DrainStart { starts += it })
        val session = never()
        val over = start(session, Told(virtual, watch))
        virtual.open().end(End.PeerFinished)
        assertSame(End.PeerFinished, over.result!!.getOrThrow().last, "the session ended as the link did")
        assertTrue(starts.isNotEmpty(), "the facts were queued for a delivery job")
        assertFailsWith<IllegalStateException> { starts.first().drain() }
    }

    private companion object {
        const val LOOPBACK = "127.0.0.1"
        const val SECOND = 1_000_000_000L
    }
}
