@file:OptIn(com.ditchoom.buffer.InternalBufferApi::class)

package com.ditchoom.sansio.testkit

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.foreignByteSegments
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.writeText
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Evidence
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.FrameKind
import com.ditchoom.outcome.InternalOutcomeApi
import com.ditchoom.outcome.LossKind
import com.ditchoom.outcome.PeerReason
import com.ditchoom.outcome.ProtocolAuthor
import com.ditchoom.outcome.RawCode
import com.ditchoom.outcome.RefusedDial
import com.ditchoom.outcome.Retry
import com.ditchoom.outcome.SpecRef
import com.ditchoom.outcome.WireCode
import com.ditchoom.outcome.render
import com.ditchoom.outcome.retry
import com.ditchoom.sansio.BudgetSpent
import com.ditchoom.sansio.CallBuilder
import com.ditchoom.sansio.Carrier
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.Credit
import com.ditchoom.sansio.DrainStart
import com.ditchoom.sansio.Driven
import com.ditchoom.sansio.DueMissed
import com.ditchoom.sansio.Fallback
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
import com.ditchoom.sansio.Observed
import com.ditchoom.sansio.Observer
import com.ditchoom.sansio.Op
import com.ditchoom.sansio.OpResult
import com.ditchoom.sansio.Outlet
import com.ditchoom.sansio.PlaceNotRun
import com.ditchoom.sansio.Probe
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.ReconnectDecide
import com.ditchoom.sansio.ReconnectDecision
import com.ditchoom.sansio.Redial
import com.ditchoom.sansio.RungName
import com.ditchoom.sansio.Seq
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.SessionAlreadyRunning
import com.ditchoom.sansio.SessionChanged
import com.ditchoom.sansio.SessionClosed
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
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The session core run on a scripted transport and a [VirtualClock]: ops on the lane, the lifecycle a watch sees, the
 * reconnect plan and its budget, close, the protocol's verdict in its own codes, carriers, capabilities and fallback.
 * Everything runs on the test's thread; time moves only when the test moves it.
 */
class SessionTest {
    // ── the protocol under test: lines out, "BYE" in means the server is shutting down ─────────────────────────────

    enum class Code(
        override val wire: Long,
    ) : WireCode {
        Normal(0),
        Shutdown(1),
        Aborted(2),
    }

    /** A carrier's handshake answered "no" with [status]. */
    @OptIn(ProtocolAuthor::class)
    class UpgradeRefused(
        val status: Int,
    ) : Failure {
        override val kind: FailureKind get() = FailureKind.declined
    }

    /** No link was made. */
    @OptIn(ProtocolAuthor::class)
    object Unreachable : Failure {
        override val kind: FailureKind get() = FailureKind.noConnection
    }

    /** A rule of the protocol, broken. */
    object Garbled : End.Violated {
        override val code: WireCode get() = Code.Aborted
        override val spec: SpecRef get() = SpecRef("chat 1.2")
        override val at: FrameKind get() = FrameKind.None
        override val path: String get() = "Chat/Line/Garbled"
        override val evidence: Evidence get() = Evidence.None

        override fun toString(): String = render()
    }

    class Chat(
        private val session: Session,
        val link: LinkAttempt,
    ) : Machine,
        Probe {
        val owed = ArrayDeque<Pair<Seq, String>>()
        var bye = false
        var probes = 0
        val ends = ArrayList<Failure>()

        override fun probe(now: Nanos) {
            probes++
        }

        override fun onBytes(
            input: Inlet,
            mark: Mark,
            now: Nanos,
        ): Want {
            val b = input.bytes
            if (b.readText(b.remaining()).contains("BYE")) bye = true
            return Want.More
        }

        override fun onFlush(
            out: Outlet,
            now: Nanos,
        ): Next {
            while (owed.isNotEmpty() && out.buffer().remaining() >= owed.first().second.length) {
                val (seq, text) = owed.removeFirst()
                out.buffer().writeText(text)
                check(session.settle(seq, OpResult(text.length.toLong())) == Settle.Settled)
            }
            return Next.Idle
        }

        override fun onEnd(
            end: Failure,
            now: Nanos,
        ) {
            ends += end
        }
    }

    class Chats : MachineFactory {
        val built = ArrayList<Chat>()
        val verdicts = ArrayList<Failure>()
        val current: Chat get() = built.last()

        override fun machine(
            session: Session,
            link: LinkAttempt,
        ): Machine = Chat(session, link).also { built += it }

        override fun verdict(end: Failure): Failure {
            verdicts += end
            return when (end) {
                End.PeerFinished ->
                    End.PeerClosed(if (built.lastOrNull()?.bye == true) Code.Shutdown else Code.Normal, PeerReason.None)
                is End.PeerReset -> End.PeerReset(Code.Aborted)
                is End.WeReset -> End.WeReset(Code.Aborted)
                else -> end
            }
        }
    }

    class Send(
        private val chats: Chats,
        private val text: String,
    ) : Op() {
        override fun save(into: CallBuilder) = Unit

        var seq = Seq(-1)
        val log = StringBuilder()

        override fun run(now: Nanos) {
            chats.current.owed.addLast(seq to text)
            log.append("run;")
        }

        override fun settled(outcome: OpResult) {
            log.append("settled ${outcome.raw};")
        }

        override fun ended(end: Failure) {
            log.append("ended $end;")
        }
    }

    // ── a scripted transport: each dial waits for the test ─────────────────────────────────────────────────────────

    class Scripted(
        override val clock: Clock,
        private val name: String,
    ) : Transport {
        override val memory: BufferFactory = BufferFactory.managed()

        val dials = ArrayList<Dial>()
        val dial: Dial get() = dials.last()

        fun pending(): Boolean = dials.isNotEmpty() && !dials.last().settled

        override suspend fun run(session: Driven): Failure = suspendCoroutine { dials += Dial(session, it, name) }

        lateinit var redial: Redial
        var atIdle: (Redial) -> Unit = {}

        override suspend fun idle(
            until: Nanos,
            redial: Redial,
        ) {
            this.redial = redial
            atIdle(redial)
            (clock as VirtualClock).sleepUntil(until, redial)
        }

        override fun toString(): String = name
    }

    class Dial(
        val driven: Driven,
        private val done: Continuation<Failure>,
        private val name: String,
    ) {
        var wakes = 0
        var settled = false
        lateinit var link: MachineHarness

        fun open(clock: VirtualClock): MachineHarness {
            driven.opened(LinkInfo.ByteStream.withRung(RungName(name)), LaneWake { wakes++ }, clock.now())
            link = MachineHarness(driven, clock, 4096, 4096)
            link.room(4096)
            return link
        }

        /** The link ended with [end]: the pump ends the machine, then `run` answers. */
        fun end(end: Failure) {
            link.end(end)
            settled = true
            done.resume(end)
        }

        /** The dial failed with [end] before any link: `run` answers without opening. */
        fun fail(end: Failure) {
            settled = true
            done.resume(end)
        }

        /** `run` answers [end] without the pump ending the machine. */
        fun answer(end: Failure) = done.resume(end)

        fun cancel() = done.resumeWithException(CancellationException("cancelled"))

        /** The pump threw [bug] on the lane: a machine's or the pump's own, not a network outcome. */
        fun threw(bug: Throwable) = done.resumeWithException(bug)
    }

    class Running(
        session: Session,
        transport: Transport,
    ) {
        var result: Result<SessionClosed>? = null
        val closed: SessionClosed get() = result!!.getOrThrow()

        init {
            suspend { session.runOn(transport) }.startCoroutine(Continuation(EmptyCoroutineContext) { result = it })
        }
    }

    /** The session's states as its observer sees them; delivered inline, on the lane, as only a test may. */
    class States : Observer {
        val seen = ArrayList<String>()
        var missed = 0
        val drains = DrainStart { it.drain() }

        override fun seen(event: Observed) {
            if (event is SessionChanged) seen += event.state.toString()
            if (event is DueMissed) missed++
        }
    }

    private val clock = VirtualClock()
    private val transport = Scripted(clock, "tcp")
    private val chats = Chats()
    private val states = States()
    private val lost = End.Lost(LossKind.Other)

    /** Retries 1 s after every end, attempt recorded. */
    private val attempts = ArrayList<Int>()
    private val everySecond =
        Reconnect.with(
            ReconnectDecide { end, attempt, now ->
                attempts += attempt
                when (end) {
                    is End.PeerClosed ->
                        if (end.code == Code.Shutdown) ReconnectDecision.GiveUp else ReconnectDecision.retryAt(Nanos(now.raw + SECOND))
                    End.WeFinished -> ReconnectDecision.GiveUp
                    else -> ReconnectDecision.retryAt(Nanos(now.raw + SECOND))
                }
            },
        )

    private fun session(
        reconnect: Reconnect = everySecond,
        limits: Limits = Limits.Default,
    ): Session = Session(chats, limits, reconnect, states, states.drains)

    private fun Session.send(op: Send): String =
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
        assertIs<LinkAttempt.After>(chats.current.link).also {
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
        assertFailsWith<PlaceNotRun> { session.settle(op.seq, OpResult(0)) }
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
        transport.dial.end(End.PeerFinished)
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
        val last = assertIs<End.PeerClosed>(run.closed.last)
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
        transport.dial.fail(Unreachable)
        assertEquals(0, chats.built.size)
        assertSame(Unreachable, run.closed.last)
        assertEquals(listOf("SessionState.Connecting(1)", "SessionState.Closed(${run.closed.last})"), states.seen)
    }

    @Test
    fun aPumpThatReturnsWithoutEndingTheMachineHasItEndedOnce() {
        val session = session(reconnect = Reconnect.Never)
        Running(session, transport)
        transport.dial.open(clock).flush()
        transport.dial.answer(lost)
        assertEquals(listOf<Failure>(lost), chats.current.ends)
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
    fun pastTheBudgetTheSessionEndsBudgetSpent() {
        val immediately = Reconnect.with(ReconnectDecide { _, _, now -> ReconnectDecision.retryAt(now) }).withBudget(3, 60.seconds)
        val run = Running(session(reconnect = immediately), transport)
        repeat(3) { transport.dial.fail(lost) }
        val spent = assertIs<BudgetSpent>(run.closed.last)
        assertEquals<Retry>(Retry.Soon, spent.kind.retry, "a later run may work")
        assertSame(lost, spent.last)
        assertEquals(3, transport.dials.size)
    }

    @Test
    fun dialsSpreadWiderThanTheWindowKeepWithinTheBudget() {
        val slow =
            Reconnect
                .with(
                    ReconnectDecide {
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
        session.close(5.seconds, RawCode(9))
        link.flush()
        transport.dial.end(End.PeerFinished)
        assertIs<End.PeerClosed>(run.closed.last)
        assertEquals(1, transport.dials.size)
        assertEquals("SessionState.Closing(5s)", states.seen[2])
    }

    @Test
    fun aLinkStillUpPastTheCloseBoundIsAbortedWithTheCloseCode() {
        val session = session()
        val run = Running(session, transport)
        val link = transport.dial.open(clock)
        session.close(5.seconds, RawCode(9))
        assertEquals(Next.wakeAt(Nanos(5 * SECOND)), link.flush())
        link.advance(5 * SECOND)
        assertEquals(listOf<Failure>(End.WeReset(RawCode(9))).toString(), chats.current.ends.toString())
        transport.dial.answer(End.WeReset(RawCode(9)))
        assertIs<End.WeReset>(run.closed.last)
    }

    @Test
    fun aStricterCloseAskedWhileAnOrderlyOneWaitsAbortsAtOnceAndALooserOneChangesNothing() {
        val session = session()
        val run = Running(session, transport)
        val link = transport.dial.open(clock)
        session.close(60.seconds, RawCode(9))
        assertEquals(Next.wakeAt(Nanos(60 * SECOND)), link.flush())
        session.close(120.seconds, RawCode(7))
        assertEquals(Next.wakeAt(Nanos(60 * SECOND)), link.flush(), "a looser ask changes nothing")
        session.close(Duration.ZERO, RawCode(8))
        link.flush()
        assertEquals(listOf<Failure>(End.WeReset(RawCode(8))).toString(), chats.current.ends.toString())
        transport.dial.answer(End.WeReset(RawCode(8)))
        assertIs<End.WeReset>(run.closed.last)
    }

    // ── hints from the transport ────────────────────────────────────────────────────────────────────────────────────

    private val hinted = everySecond.withHintPace(1.seconds).withOfflineEvery(30.seconds)

    private fun failIfDialling() {
        if (transport.pending()) transport.dial.fail(lost)
    }

    @Test
    fun aHintedDialIsImmediateAndCountsEndsInARowAfresh() {
        val session = session(reconnect = hinted)
        Running(session, transport)
        transport.dial.fail(lost)
        clock.advance(SECOND)
        transport.dial.fail(lost)
        clock.advance(100_000_000)
        assertEquals(2, transport.dials.size)
        transport.redial.dialNow()
        assertEquals(3, transport.dials.size, "dialled at once, not at the plan's second")
        transport.dial.fail(lost)
        assertEquals(listOf(1, 2, 1), attempts, "the end after the hint counted from 1")
    }

    @Test
    fun hintedDialsAreSpacedByThePaceAndSpendNoBudget() {
        val session = session(reconnect = hinted.withBudget(2, 60.seconds))
        val run = Running(session, transport)
        transport.dial.fail(lost)
        repeat(10) {
            transport.redial.dialNow()
            clock.advance(100_000_000)
            failIfDialling()
        }
        assertEquals(null, run.result, "ten hints passed a budget of two")
        assertTrue(transport.dials.size <= 3, "a second's pace, a second of hints: ${transport.dials.size} dials")
    }

    @Test
    fun aTunnelSpendsNoBudgetAndTheNetworkReturningDialsAtOnce() {
        val session = session(reconnect = hinted.withBudget(3, 60.seconds))
        val run = Running(session, transport)
        // The transport tells again at every wait, as a socket's does from its monitor.
        transport.atIdle = { it.offline() }
        transport.dial.fail(lost)
        repeat(600) {
            clock.advance(SECOND)
            failIfDialling()
        }
        assertEquals(null, run.result, "ten minutes offline did not end the session")
        assertTrue(transport.dials.size in 18..22, "one dial per 30 s offline, not per plan: ${transport.dials.size}")
        val before = transport.dials.size
        transport.atIdle = {}
        transport.redial.dialNow()
        assertEquals(before + 1, transport.dials.size, "the network is back: dial now")
    }

    @Test
    fun aMonitorThatSaysOfflineStillGetsADialAtTheOfflinePaceAndALivingLinkEndsTheDoubt() {
        val session = session(reconnect = hinted)
        Running(session, transport)
        transport.dial.fail(lost)
        transport.redial.offline()
        clock.advance(29 * SECOND)
        assertEquals(1, transport.dials.size)
        clock.advance(SECOND)
        assertEquals(2, transport.dials.size, "the offline pace came round")
        transport.dial.open(clock).flush()
        transport.dial.end(lost)
        clock.advance(SECOND)
        assertEquals(3, transport.dials.size, "the plan's pace again, the offline word spent")
    }

    @Test
    fun aMonitorThatSaysOnlineButIsWrongCostsOneDialThenThePlanAgain() {
        val session = session(reconnect = hinted)
        Running(session, transport)
        transport.dial.fail(lost)
        transport.redial.dialNow()
        assertEquals(2, transport.dials.size)
        transport.dial.fail(lost)
        clock.advance(SECOND - 1)
        assertEquals(2, transport.dials.size)
        clock.advance(1)
        assertEquals(3, transport.dials.size, "no more hints: the plan's one second")
    }

    @Test
    fun aChangeFlappingFiftyTimesInFiveSecondsIsASmallNumberOfDials() {
        val session = session(reconnect = hinted)
        Running(session, transport)
        transport.dial.fail(lost)
        repeat(50) { i ->
            if (i % 2 == 0) transport.redial.dialNow() else transport.redial.offline()
            clock.advance(100_000_000)
            failIfDialling()
        }
        assertTrue(transport.dials.size <= 7, "at most one hinted dial a second: ${transport.dials.size}")
    }

    @Test
    fun aChangeThatLandsJustBeforeTheSessionSleepsStillDialsNow() {
        val session = session(reconnect = hinted)
        Running(session, transport)
        transport.atIdle = {
            transport.atIdle = {}
            it.dialNow()
        }
        transport.dial.fail(lost)
        assertEquals(2, transport.dials.size, "the change raced the timer and won")
    }

    @Test
    fun aCloseThatLandsBetweenTheHintAndTheDialDialsNothing() {
        val session = session(reconnect = hinted)
        val run = Running(session, transport)
        transport.dial.fail(lost)
        transport.redial.dialNow()
        transport.dial.fail(lost)
        transport.atIdle = {
            transport.atIdle = {}
            session.close(5.seconds, RawCode(9))
        }
        transport.redial.dialNow()
        assertSame(End.WeFinished, run.closed.last)
        assertEquals(2, transport.dials.size, "the paced dial never happened")
    }

    @Test
    fun aCloseWhileWaitingWakesTheSleepAtOnce() {
        val session = session(reconnect = hinted)
        val run = Running(session, transport)
        transport.dial.fail(lost)
        session.close(5.seconds, RawCode(9))
        assertSame(End.WeFinished, run.closed.last, "no wait for the retry time")
        assertEquals(1, transport.dials.size)
    }

    @Test
    fun aCloseWhileWaitingEndsAtTheRetryTimeWithoutDialling() {
        val session = session()
        val run = Running(session, transport)
        transport.dial.fail(lost)
        session.close(5.seconds, RawCode(9))
        clock.advance(SECOND)
        assertSame(End.WeFinished, run.closed.last)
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
        assertEquals("run;ended ${End.WeFinished};", held.log.toString())
        assertEquals(listOf<Failure>(End.WeFinished), chats.current.ends)
        assertEquals("SessionState.Closed(${End.WeFinished})", states.seen.last())
    }

    @Test
    fun aThrowOnTheLaneEndsEveryWaiterWithThrewHoldingItAndIsRethrown() {
        val session = session()
        val run = Running(session, transport)
        val link = transport.dial.open(clock)
        link.room(0)
        val held = Send(chats, "held")
        session.send(held)
        link.flush()
        val bug = IllegalStateException("a machine's bug")
        transport.dial.threw(bug)
        assertSame(bug, run.result!!.exceptionOrNull(), "the runner gets the throwable")
        val end = assertIs<End.Threw>(chats.current.ends.single(), "never a clean end")
        assertSame(bug, end.cause)
        assertEquals("run;ended $end;", held.log.toString())
        assertEquals("SessionState.Closed($end)", states.seen.last())
        assertEquals("ended $end", session.send(Send(chats, "late")), "a later call gets the same end")
        assertEquals(1, transport.dials.size, "a bug is not redialled")
    }

    @Test
    fun aMachineWhoseOnEndAlsoThrowsStillEndsEveryWaiter() {
        val throwing =
            object : MachineFactory {
                override fun machine(
                    session: Session,
                    link: LinkAttempt,
                ): Machine =
                    object : Machine by Chat(session, link) {
                        override fun onEnd(
                            end: Failure,
                            now: Nanos,
                        ) = throw IllegalStateException("onEnd's own bug")
                    }

                override fun verdict(end: Failure): Failure = end
            }
        val session = Session(throwing, Limits.Default, everySecond, states, states.drains)
        val run = Running(session, transport)
        transport.dial.open(clock).room(0)
        val held = Send(chats, "held")
        assertEquals("Submit.Queued", session.send(held))
        val bug = IllegalStateException("a machine's bug")
        transport.dial.threw(bug)
        assertSame(bug, run.result!!.exceptionOrNull())
        assertEquals("onEnd's own bug", bug.suppressedExceptions.single().message)
        assertTrue(held.log.toString().startsWith("ended Failure/End/Broke/Threw"), held.log.toString())
    }

    // ── carriers, capabilities, fallback ────────────────────────────────────────────────────────────────────────────

    /** A carrier whose handshake is the peer's "OK\n"; "NO\n" refuses with status 403. */
    class Handshake : Carrier {
        override fun carry(
            above: Machine,
            wake: LaneWake,
        ): Machine = Gate(above)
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
            state = if (b.readText(b.remaining()).startsWith("OK")) "open" else "refused"
            return Want.More
        }

        override fun onFlush(
            out: Outlet,
            now: Nanos,
        ): Next =
            when (state) {
                "open" -> above.onFlush(out, now)
                "refused" -> Next.abort(RawCode(403))
                else -> Next.Idle
            }

        override fun onEnd(
            end: Failure,
            now: Nanos,
        ) = above.onEnd(if (state == "refused") UpgradeRefused(403) else end, now)
    }

    @Test
    fun underACarrierTheMachineIsBuiltOnlyAfterTheHandshakeAndCapabilitiesAreFoundTopDown() {
        val session = session()
        val wrapped =
            object : Transport {
                override val memory: BufferFactory = BufferFactory.managed()

                override val clock: Clock = this@SessionTest.clock

                override suspend fun run(session: Driven): Failure = transport.run(session.under(Handshake()))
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
                override val memory: BufferFactory = BufferFactory.managed()

                override val clock: Clock = this@SessionTest.clock

                override suspend fun run(session: Driven): Failure = ws.run(session.under(Handshake()))
            }
        val session = session()
        val run = Running(session, Fallback.of(wsOverHandshake, tcp))
        val refused = ws.dial.open(clock)
        refused.feed("NO\n")
        ws.dial.answer(End.WeReset(RawCode(403)))
        assertEquals(0, chats.built.size, "the refused rung never reached the machine")
        tcp.dial.open(clock).flush()
        assertEquals("SessionState.Live(tcp)", states.seen[1])
        tcp.dial.end(lost)
        clock.advance(SECOND)
        assertEquals(2, tcp.dials.size, "the next dial starts at the rung that opened")
        assertEquals(1, ws.dials.size)
        tcp.dial.fail(Unreachable)
        ws.dial.open(clock).feed("NO\n")
        ws.dial.answer(End.WeReset(RawCode(403)))
        clock.advance(SECOND)
        assertEquals(null, run.result)
        assertIs<UpgradeRefused>(chats.verdicts.last(), "the end the session saw is the carrier's, not the pump's")
    }

    /** Keeps every byte offered with [credit] and takes the credit back in each flush. */
    class Keeper(
        private val credit: Credit,
    ) : Machine {
        val kept = ArrayList<ByteSegments>()
        var taken = 0L

        override fun onBytes(
            input: Inlet,
            mark: Mark,
            now: Nanos,
        ): Want {
            kept += input.keep(input.bytes.remaining(), credit)
            return Want.More
        }

        override fun onFlush(
            out: Outlet,
            now: Nanos,
        ): Next {
            taken += credit.take().inWholeBytes
            return Next.Idle
        }

        override fun onEnd(
            end: Failure,
            now: Nanos,
        ) = Unit
    }

    /** A carrier whose bytes for the machine above are its own copy (a decoder's output), not the link's. */
    class Copying : Carrier {
        override fun carry(
            above: Machine,
            wake: LaneWake,
        ): Machine =
            object : Machine {
                override fun onBytes(
                    input: Inlet,
                    mark: Mark,
                    now: Nanos,
                ): Want {
                    val own = BufferFactory.managed().allocate(input.bytes.remaining().bytes)
                    own.write(input.bytes)
                    own.resetForRead()
                    return above.onBytes(Own(own, wake), mark, now)
                }

                override fun onFlush(
                    out: Outlet,
                    now: Nanos,
                ): Next = above.onFlush(out, now)

                override fun onEnd(
                    end: Failure,
                    now: Nanos,
                ) = above.onEnd(end, now)
            }
    }

    /** The carrier's own bytes offered up: a keep with a credit hands it back on the link's [wake] when released. */
    class Own(
        override val bytes: ReadBuffer,
        private val wake: LaneWake,
    ) : Inlet {
        override fun keep(length: Int): ByteSegments = keep(length, Credit())

        override fun keep(
            length: Int,
            credit: Credit,
        ): ByteSegments {
            val view = bytes.slice()
            view.setLimit(length)
            bytes.position(bytes.position() + length)
            return foreignByteSegments(listOf(view)) { credit.released(length.bytes, wake) }
        }
    }

    @Test
    fun aCarrierCreditsBytesItHoldsItselfOnTheLinksWake() {
        val credit = Credit()
        val keeper = Keeper(credit)
        val factory =
            object : MachineFactory {
                override fun machine(
                    session: Session,
                    link: LinkAttempt,
                ): Machine = keeper

                override fun verdict(end: Failure): Failure = end
            }
        val session = Session(factory, Limits.Default, Reconnect.Never)
        val copied =
            object : Transport {
                override val memory: BufferFactory = BufferFactory.managed()

                override val clock: Clock = this@SessionTest.clock

                override suspend fun run(session: Driven): Failure = transport.run(session.under(Copying()))
            }
        Running(session, copied)
        val link = transport.dial.open(clock)
        link.feed("12345")
        val wakes = transport.dial.wakes
        keeper.kept.single().close()
        assertEquals(wakes + 1, transport.dial.wakes, "the release woke the link's lane")
        link.flush()
        assertEquals(5L, keeper.taken, "the machine above took its credit back")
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
                        ReconnectDecide {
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
        assertEquals(ReconnectDecision.GiveUp, decide.decide(Garbled, 1, Nanos(0)))
        assertTrue(
            decide.decide(End.Truncated(FrameKind.None, 2, 1), 1, Nanos(0)) != ReconnectDecision.GiveUp,
            "a cut frame is a dropped link: dial again",
        )
        assertEquals(ReconnectDecision.GiveUp, decide.decide(End.WeFinished, 1, Nanos(0)))
        assertEquals(ReconnectDecision.GiveUp, decide.decide(End.Threw(IllegalStateException("bug")), 1, Nanos(0)), "a bug repeats")
    }

    /** An answer that says the same dial fails again. */
    @OptIn(InternalOutcomeApi::class, ProtocolAuthor::class)
    private object SaysNotAsIs : RefusedDial {
        override val kind: FailureKind get() = FailureKind.declined
    }

    /** The slow pace counts the answers that ask for it, not the ends before them: a peer that was away and then refuses once is dialed soon. */
    @Test
    fun theSlowPaceCountsOnlyTheAnswersThatAskForIt() {
        val run = Running(session(reconnect = Reconnect.Default), transport)

        fun waitAfter(end: Failure): Long {
            val dials = transport.dials.size
            transport.dial.fail(end)
            var waited = 0L
            while (transport.dials.size == dials) {
                clock.advance(SECOND)
                waited++
            }
            return waited
        }
        repeat(20) { waitAfter(Unreachable) }
        val refused = List(12) { waitAfter(SaysNotAsIs) }
        assertTrue(refused[0] <= 30, "the first such answer waited ${refused[0]} s")
        assertTrue(refused.last() in 300..600, "the twelfth in a row waited ${refused.last()} s")
        assertTrue(waitAfter(Unreachable) <= 30)
        assertTrue(waitAfter(SaysNotAsIs) <= 30, "another end between them starts the count again")
        assertEquals(null, run.result)
    }

    @Test
    fun theDefaultPlanStopsAtAFailureTheSameDialWouldMeetAgainAndReportsIt() {
        val session = session(reconnect = Reconnect.Default)
        val run = Running(session, transport)
        transport.dial.fail(Unreachable)
        clock.advance(SECOND)
        assertEquals(2, transport.dials.size, "a peer that may come back is dialled again")
        val untrusted = UpgradeRefused(403)
        transport.dial.fail(untrusted)
        clock.advance(60 * SECOND)
        assertSame(untrusted, run.closed.last)
        assertEquals(2, transport.dials.size, "a rejection is not")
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
