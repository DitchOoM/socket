package com.ditchoom.sansio.testkit

import com.ditchoom.sansio.BudgetSpent
import com.ditchoom.sansio.Carrier
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.Driven
import com.ditchoom.sansio.End
import com.ditchoom.sansio.EndDetail
import com.ditchoom.sansio.FailureKind
import com.ditchoom.sansio.Fallback
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.Inlet
import com.ditchoom.sansio.LaneWake
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.LinkAttempt
import com.ditchoom.sansio.LinkInfo
import com.ditchoom.sansio.LinkNotOpen
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.MachineFactory
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.MixedClocks
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Next
import com.ditchoom.sansio.Op
import com.ditchoom.sansio.Outcome
import com.ditchoom.sansio.Outlet
import com.ditchoom.sansio.PeerReason
import com.ditchoom.sansio.PlaceNotRun
import com.ditchoom.sansio.Probe
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.ReconnectDecide
import com.ditchoom.sansio.ReconnectDecision
import com.ditchoom.sansio.ResetCode
import com.ditchoom.sansio.RungName
import com.ditchoom.sansio.Seq
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.SessionAlreadyRunning
import com.ditchoom.sansio.SessionClosed
import com.ditchoom.sansio.SessionState
import com.ditchoom.sansio.SessionWatch
import com.ditchoom.sansio.Settle
import com.ditchoom.sansio.Submit
import com.ditchoom.sansio.Transport
import com.ditchoom.sansio.Want
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.cancellation.CancellationException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.startCoroutine
import kotlin.coroutines.suspendCoroutine
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The session core run on a scripted transport and a [VirtualClock]: ops on the lane, the lifecycle a watch sees, the
 * reconnect plan and its budget, close, the protocol's verdict in its own codes, carriers, capabilities and fallback.
 * Everything runs on the test's thread; time moves only when the test moves it.
 */
class SessionTest {
    // ── the protocol under test: lines out, "BYE" in means the server is shutting down ─────────────────────────────

    sealed interface Code {
        object Normal : Code

        object Shutdown : Code

        object Aborted : Code
    }

    class Status(
        val code: Int,
    ) : EndDetail

    class Chat(
        private val session: Session<Code>,
        val link: LinkAttempt<Code>,
    ) : Machine,
        Probe {
        val owed = ArrayDeque<Pair<Seq, String>>()
        var bye = false
        var probes = 0
        val ends = ArrayList<End<*>>()

        override fun probe(now: Nanos) {
            probes++
        }

        override fun onBytes(
            input: Inlet,
            mark: Mark,
            now: Nanos,
        ): Want {
            val b = input.bytes
            if (b.readString(b.remaining()).contains("BYE")) bye = true
            return Want.More
        }

        override fun onFlush(
            out: Outlet,
            now: Nanos,
        ): Next {
            while (owed.isNotEmpty() && out.buffer().remaining() >= owed.first().second.length) {
                val (seq, text) = owed.removeFirst()
                out.buffer().writeString(text)
                check(session.settle(seq, Outcome(text.length.toLong())) == Settle.Settled)
            }
            return Next.Idle
        }

        override fun onEnd(
            end: End<*>,
            now: Nanos,
        ) {
            ends += end
        }
    }

    class Chats : MachineFactory<Code> {
        val built = ArrayList<Chat>()
        val verdicts = ArrayList<End<*>>()
        val current: Chat get() = built.last()

        override fun machine(
            session: Session<Code>,
            link: LinkAttempt<Code>,
        ): Machine = Chat(session, link).also { built += it }

        override fun verdict(end: End<*>): End<Code> {
            verdicts += end
            return when (end) {
                is End.ByPeer.Finished<*> ->
                    End.ByPeer.Finished(
                        if (built.lastOrNull()?.bye ==
                            true
                        ) {
                            Code.Shutdown
                        } else {
                            Code.Normal
                        },
                        end.reason,
                        end.trailers,
                    )
                is End.ByPeer.Reset<*> -> End.ByPeer.Reset(Code.Aborted, end.reason)
                End.ByUs.Finished -> End.ByUs.Finished
                is End.ByUs.Reset<*> -> End.ByUs.Reset(Code.Aborted)
                is End.Failed.Link -> end
                is End.Failed.Bound -> end
                is End.Failed.Protocol<*> -> End.Failed.Protocol.Violation(Code.Aborted, end.detail)
            }
        }
    }

    class Send(
        private val chats: Chats,
        private val text: String,
    ) : Op() {
        var seq = Seq(-1)
        val log = StringBuilder()

        override fun run(now: Nanos) {
            chats.current.owed.addLast(seq to text)
            log.append("run;")
        }

        override fun settled(outcome: Outcome) {
            log.append("settled ${outcome.raw};")
        }

        override fun ended(end: End<*>) {
            log.append("ended $end;")
        }
    }

    // ── a scripted transport: each dial waits for the test ─────────────────────────────────────────────────────────

    class Scripted(
        override val clock: Clock,
        private val name: String,
    ) : Transport {
        val dials = ArrayList<Dial>()
        val dial: Dial get() = dials.last()

        override suspend fun run(session: Driven): End<*> = suspendCoroutine { dials += Dial(session, it, name) }

        override fun toString(): String = name
    }

    class Dial(
        val driven: Driven,
        private val done: Continuation<End<*>>,
        private val name: String,
    ) {
        var wakes = 0
        lateinit var link: MachineHarness

        fun open(clock: VirtualClock): MachineHarness {
            driven.opened(LinkInfo.ByteStream.withRung(RungName(name)), LaneWake { wakes++ }, clock.now())
            link = MachineHarness(driven, clock, 4096, 4096)
            link.room(4096)
            return link
        }

        /** The link ended with [end]: the pump ends the machine, then `run` answers. */
        fun end(end: End<*>) {
            link.end(end)
            done.resume(end)
        }

        /** The dial failed with [end] before any link: `run` answers without opening. */
        fun fail(end: End<*>) = done.resume(end)

        /** `run` answers [end] without the pump ending the machine. */
        fun answer(end: End<*>) = done.resume(end)

        fun cancel() = done.resumeWithException(CancellationException("cancelled"))
    }

    class Running<C>(
        session: Session<C>,
        transport: Transport,
    ) {
        var result: Result<SessionClosed<C>>? = null
        val closed: SessionClosed<C> get() = result!!.getOrThrow()

        init {
            suspend { session.runOn(transport) }.startCoroutine(Continuation(EmptyCoroutineContext) { result = it })
        }
    }

    class States : SessionWatch {
        val seen = ArrayList<String>()

        override fun changed(state: SessionState) {
            seen += state.toString()
        }
    }

    private val clock = VirtualClock()
    private val transport = Scripted(clock, "tcp")
    private val chats = Chats()
    private val states = States()
    private val lost = End.Failed.Link.Lost(EndDetail.None)

    /** Retries 1 s after every end, attempt recorded. */
    private val attempts = ArrayList<Int>()
    private val everySecond =
        Reconnect.with(
            ReconnectDecide<Code> { end, attempt, now ->
                attempts += attempt
                when (end) {
                    is End.ByPeer.Finished ->
                        if (end.code ==
                            Code.Shutdown
                        ) {
                            ReconnectDecision.GiveUp
                        } else {
                            ReconnectDecision.retryAt(Nanos(now.raw + SECOND))
                        }
                    is End.ByPeer.Reset, is End.ByUs.Reset, is End.Failed -> ReconnectDecision.retryAt(Nanos(now.raw + SECOND))
                    End.ByUs.Finished -> ReconnectDecision.GiveUp
                }
            },
        )

    private fun session(
        reconnect: Reconnect<in Code> = everySecond,
        limits: Limits = Limits.Default,
    ): Session<Code> = Session(chats, limits, reconnect, states)

    private fun Session<Code>.send(op: Send): String =
        reserve(op, { "full" }, { "ended $it" }) { seq ->
            op.seq = seq
            submit(seq).toString()
        }

    // ── ops ─────────────────────────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun anOpRunsOnTheLaneAfterItsWakeAndTheMachineSettlesIt() {
        val session = session()
        Running(session, transport)
        val link = transport.dial.open(clock)
        val op = Send(chats, "hello\n")
        assertEquals("Submit.Queued", session.send(op))
        assertEquals("", op.log.toString(), "the caller's thread runs nothing")
        assertEquals(1, transport.dial.wakes)
        link.flush()
        assertEquals("hello\n", link.written())
        assertEquals("run;settled 6;", op.log.toString())
    }

    @Test
    fun anOpSubmittedWhileDownRunsOnTheNextLinksMachine() {
        val session = session()
        Running(session, transport)
        transport.dial.open(clock)
        transport.dial.end(lost)
        val op = Send(chats, "later\n")
        assertEquals("Submit.Queued", session.send(op))
        clock.advance(SECOND)
        val link = transport.dial.open(clock)
        assertEquals("later\n", link.written(), "the inbox drains on the new link's first turn")
        assertEquals("run;settled 6;", op.log.toString())
        assertIs<LinkAttempt.After<*>>(chats.current.link).also {
            assertEquals(2, it.number)
            assertSame(lost, it.previous)
        }
    }

    @Test
    fun pastTheInFlightLimitAReserveIsRefused() {
        val session = session(limits = Limits.Default.withMaxInFlightOps(1))
        Running(session, transport)
        transport.dial.open(clock)
        assertEquals("Submit.Queued", session.send(Send(chats, "a")))
        assertEquals("full", session.send(Send(chats, "b")))
    }

    @Test
    fun theMachineSettlingAPlaceThatNeverRanIsRefusedTyped() {
        val session = session()
        Running(session, transport)
        transport.dial.open(clock)
        val op = Send(chats, "x")
        session.reserve(op, { }, { }) { op.seq = it }
        assertFailsWith<PlaceNotRun> { session.settle(op.seq, Outcome(0)) }
    }

    // ── the lifecycle ───────────────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun theWatchSeesEveryStateInOrderAndTheVerdictIsInTheProtocolsCodes() {
        val session = session()
        val run = Running(session, transport)
        val link = transport.dial.open(clock)
        link.flush()
        transport.dial.end(lost)
        clock.advance(SECOND)
        transport.dial.open(clock).feed("BYE\n")
        transport.dial.end(End.ByPeer.Finished(Unit, PeerReason.None, Fields.Empty))
        assertEquals(
            listOf(
                "SessionState.Connecting(1)",
                "SessionState.Live(tcp)",
                "SessionState.Waiting(1s, $lost)",
                "SessionState.Connecting(2)",
                "SessionState.Live(tcp)",
                "SessionState.Closed(${run.closed.last})",
            ),
            states.seen,
        )
        val last = assertIs<End.ByPeer.Finished<*>>(run.closed.last)
        assertSame(Code.Shutdown, last.code, "the machine's own record decides the code")
        assertEquals(listOf(1, 2), attempts, "neither link stayed up 10 s")
    }

    @Test
    fun endsInARowCountUntilALinkStaysUpThenStartAgain() {
        val session = session(reconnect = everySecond.withStableAfter(10.seconds))
        Running(session, transport)
        transport.dial.fail(lost)
        clock.advance(SECOND)
        transport.dial.open(clock).flush()
        transport.dial.end(lost)
        clock.advance(SECOND)
        transport.dial.open(clock).flush()
        clock.advance(10 * SECOND)
        transport.dial.end(lost)
        assertEquals(listOf(1, 2, 1), attempts, "a dial that failed, a link that lived 0 s, a link that lived 10 s")
    }

    @Test
    fun aLinkThatNeverReachesTheMachineBuildsNoMachineAndItsEndPassesThrough() {
        val session = session(reconnect = Reconnect.Never)
        val run = Running(session, transport)
        transport.dial.fail(End.Failed.Link.Unreachable(Status(0)))
        assertEquals(0, chats.built.size)
        assertIs<End.Failed.Link.Unreachable>(run.closed.last)
        assertEquals(listOf("SessionState.Connecting(1)", "SessionState.Closed(${run.closed.last})"), states.seen)
    }

    @Test
    fun aPumpThatReturnsWithoutEndingTheMachineHasItEndedOnce() {
        val session = session(reconnect = Reconnect.Never)
        Running(session, transport)
        transport.dial.open(clock).flush()
        transport.dial.answer(lost)
        assertEquals(listOf<End<*>>(lost), chats.current.ends)
    }

    @Test
    fun aPumpCallingTheSessionBeforeOpeningIsRefusedTyped() {
        val session = session()
        Running(session, transport)
        assertFailsWith<LinkNotOpen> { MachineHarness(transport.dial.driven).flush() }
    }

    @Test
    fun aSecondRunWhileRunningIsRefusedTyped() {
        val session = session()
        Running(session, transport)
        val second = Running(session, transport)
        assertIs<SessionAlreadyRunning>(second.result!!.exceptionOrNull())
    }

    // ── the end ─────────────────────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun whenThePlanGivesUpEveryHeldPlaceEndsAndLaterReservesAnswerTheEnd() {
        val session = session(reconnect = Reconnect.Never)
        val run = Running(session, transport)
        val link = transport.dial.open(clock)
        link.room(0)
        val held = Send(chats, "never written")
        session.send(held)
        link.flush()
        transport.dial.end(lost)
        assertSame(lost, run.closed.last)
        assertEquals("run;ended $lost;", held.log.toString())
        assertEquals("ended $lost", session.send(Send(chats, "after")))
    }

    @Test
    fun pastTheBudgetTheSessionEndsRetryBudgetExhausted() {
        val immediately = Reconnect.with(ReconnectDecide<Code> { _, _, now -> ReconnectDecision.retryAt(now) }).withBudget(3, 60.seconds)
        val run = Running(session(reconnect = immediately), transport)
        repeat(3) { transport.dial.fail(lost) }
        val last = assertIs<End.Failed.Bound.Other>(run.closed.last)
        assertEquals(FailureKind.RetryBudgetExhausted, last.kind)
        val spent = assertIs<BudgetSpent>(last.detail)
        assertSame(lost, spent.last)
        assertEquals(3, transport.dials.size)
    }

    @Test
    fun dialsSpreadWiderThanTheWindowKeepWithinTheBudget() {
        val slow =
            Reconnect
                .with(
                    ReconnectDecide<Code> {
                        _,
                        _,
                        now,
                        ->
                        ReconnectDecision.retryAt(Nanos(now.raw + 30 * SECOND))
                    },
                ).withBudget(3, 60.seconds)
        val run = Running(session(reconnect = slow), transport)
        repeat(6) {
            transport.dial.fail(lost)
            clock.advance(30 * SECOND)
        }
        assertEquals(null, run.result, "3 dials in any 60 s")
        assertEquals(7, transport.dials.size)
    }

    @Test
    fun closeEndsAfterTheOrderlyEndWithoutReconnecting() {
        val session = session()
        val run = Running(session, transport)
        val link = transport.dial.open(clock)
        session.close(5.seconds, ResetCode(9))
        link.flush()
        transport.dial.end(End.ByPeer.Finished(Unit, PeerReason.None, Fields.Empty))
        assertIs<End.ByPeer.Finished<*>>(run.closed.last)
        assertEquals(1, transport.dials.size)
        assertEquals("SessionState.Closing(5s)", states.seen[2])
    }

    @Test
    fun aLinkStillUpPastTheCloseBoundIsAbortedWithTheCloseCode() {
        val session = session()
        val run = Running(session, transport)
        val link = transport.dial.open(clock)
        session.close(5.seconds, ResetCode(9))
        assertEquals(Next.wakeAt(Nanos(5 * SECOND)), link.flush())
        link.advance(5 * SECOND)
        assertEquals(listOf<End<*>>(End.ByUs.Reset(ResetCode(9))).toString(), chats.current.ends.toString())
        transport.dial.answer(End.ByUs.Reset(ResetCode(9)))
        assertIs<End.ByUs.Reset<*>>(run.closed.last)
    }

    @Test
    fun aCloseWhileWaitingEndsAtTheRetryTimeWithoutDialling() {
        val session = session()
        val run = Running(session, transport)
        transport.dial.fail(lost)
        session.close(5.seconds, ResetCode(9))
        clock.advance(SECOND)
        assertSame(End.ByUs.Finished, run.closed.last)
        assertEquals(1, transport.dials.size)
    }

    @Test
    fun cancellingTheRunEndsTheSessionAndEveryHeldPlace() {
        val session = session()
        val run = Running(session, transport)
        val link = transport.dial.open(clock)
        link.room(0)
        val held = Send(chats, "held")
        session.send(held)
        link.flush()
        transport.dial.cancel()
        assertIs<CancellationException>(run.result!!.exceptionOrNull())
        assertEquals("run;ended ${End.ByUs.Finished};", held.log.toString())
        assertEquals(listOf<End<*>>(End.ByUs.Finished), chats.current.ends)
        assertEquals("SessionState.Closed(${End.ByUs.Finished})", states.seen.last())
    }

    // ── carriers, capabilities, fallback ────────────────────────────────────────────────────────────────────────────

    /** A carrier whose handshake is the peer's "OK\n"; "NO\n" refuses with status 403. */
    class Handshake : Carrier {
        override fun carry(above: Machine): Machine = Gate(above)
    }

    class Gate(
        private val above: Machine,
    ) : Machine,
        Probe {
        private var state = "waiting"

        override fun probe(now: Nanos) = Unit

        override fun onBytes(
            input: Inlet,
            mark: Mark,
            now: Nanos,
        ): Want {
            if (state == "open") return above.onBytes(input, mark, now)
            val b = input.bytes
            state = if (b.readString(b.remaining()).startsWith("OK")) "open" else "refused"
            return Want.More
        }

        override fun onFlush(
            out: Outlet,
            now: Nanos,
        ): Next =
            when (state) {
                "open" -> above.onFlush(out, now)
                "refused" -> Next.abort(ResetCode(403))
                else -> Next.Idle
            }

        override fun onEnd(
            end: End<*>,
            now: Nanos,
        ) = above.onEnd(if (state == "refused") End.Failed.Link.Refused(Status(403), PeerReason.None) else end, now)
    }

    @Test
    fun underACarrierTheMachineIsBuiltOnlyAfterTheHandshakeAndCapabilitiesAreFoundTopDown() {
        val session = session()
        val wrapped =
            object : Transport {
                override val clock: Clock = this@SessionTest.clock

                override suspend fun run(session: Driven): End<*> = transport.run(session.under(Handshake()))
            }
        Running(session, wrapped)
        val link = transport.dial.open(clock)
        assertEquals(0, chats.built.size, "the handshake is not done")
        assertEquals("absent", session.capability<Chat, String>({ "chat" }, { "absent" }))
        assertEquals("gate", session.capability<Gate, String>({ "gate" }, { "absent" }))
        link.feed("OK\n")
        assertEquals(1, chats.built.size)
        assertEquals("chat", session.capability<Probe, String>({ if (it is Chat) "chat" else "gate" }, { "absent" }))
        assertEquals("SessionState.Live(tcp)", states.seen[1])
    }

    @Test
    fun aFallbackMovesPastARefusedRungAndStartsNextTimeAtTheRungThatOpened() {
        val ws = Scripted(clock, "ws")
        val tcp = Scripted(clock, "tcp")
        val wsOverHandshake =
            object : Transport {
                override val clock: Clock = this@SessionTest.clock

                override suspend fun run(session: Driven): End<*> = ws.run(session.under(Handshake()))
            }
        val session = session()
        val run = Running(session, Fallback.of(wsOverHandshake, tcp))
        val refused = ws.dial.open(clock)
        refused.feed("NO\n")
        ws.dial.answer(End.ByUs.Reset(ResetCode(403)))
        assertEquals(0, chats.built.size, "the refused rung never reached the machine")
        tcp.dial.open(clock).flush()
        assertEquals("SessionState.Live(tcp)", states.seen[1])
        tcp.dial.end(lost)
        clock.advance(SECOND)
        assertEquals(2, tcp.dials.size, "the next dial starts at the rung that opened")
        assertEquals(1, ws.dials.size)
        tcp.dial.fail(End.Failed.Link.Unreachable(Status(0)))
        ws.dial.open(clock).feed("NO\n")
        ws.dial.answer(End.ByUs.Reset(ResetCode(403)))
        clock.advance(SECOND)
        assertEquals(null, run.result)
        assertIs<End.Failed.Link.Refused>(chats.verdicts.last(), "the end the session saw is the carrier's, not the pump's")
    }

    @Test
    fun aFallbackRefusesRungsOnDifferentClocks() {
        val other = Scripted(VirtualClock(), "other")
        val e = assertFailsWith<MixedClocks> { Fallback.of(transport, other) }
        assertSame(clock, e.first)
        assertSame(other.clock, e.other)
    }

    @Test
    fun theWaitingStateCarriesTheTimeLeftFromWhenItWasReported() {
        val session =
            session(
                reconnect =
                    Reconnect.with(
                        ReconnectDecide<Code> {
                            _,
                            _,
                            now,
                            ->
                            ReconnectDecision.retryAt(Nanos(now.raw + 1500))
                        },
                    ),
            )
        Running(session, transport)
        clock.advance(500)
        transport.dial.fail(lost)
        assertEquals("SessionState.Waiting(${1500.nanoseconds}, $lost)", states.seen.last())
    }

    @Test
    fun theDefaultPlanBacksOffWithinItsBoundsAndGivesUpOnAViolation() {
        val decide = Reconnect.Exponential
        for (attempt in 1..12) {
            val at =
                decide.decide(lost, attempt, Nanos(1_000)).fold({ -1L }) { it.raw - 1_000 }
            val full = minOf(30 * SECOND, 250_000_000L shl minOf(attempt - 1, 7))
            assertTrue(at in full / 2..full, "attempt $attempt waited $at of $full")
        }
        assertEquals(ReconnectDecision.GiveUp, decide.decide(End.Failed.Protocol.Violation(Code.Aborted, EndDetail.None), 1, Nanos(0)))
        assertEquals(ReconnectDecision.GiveUp, decide.decide(End.ByUs.Finished, 1, Nanos(0)))
    }

    @Test
    fun aSubmitAfterTheEndIsGone() {
        val session = session(reconnect = Reconnect.Never)
        val run = Running(session, transport)
        val op = Send(chats, "x")
        session.reserve(op, { }, { }) { op.seq = it }
        transport.dial.fail(lost)
        assertSame(lost, run.closed.last)
        assertEquals(Submit.Gone, session.submit(op.seq))
        assertEquals("ended $lost;", op.log.toString())
    }

    private companion object {
        const val SECOND = 1_000_000_000L
    }
}
