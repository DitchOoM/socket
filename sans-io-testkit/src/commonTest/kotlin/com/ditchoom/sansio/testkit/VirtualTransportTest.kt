@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose

package com.ditchoom.sansio.testkit

import com.ditchoom.sansio.End
import com.ditchoom.sansio.EndDetail
import com.ditchoom.sansio.Inlet
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.LinkAttempt
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.MachineFactory
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Next
import com.ditchoom.sansio.Op
import com.ditchoom.sansio.Outcome
import com.ditchoom.sansio.Outlet
import com.ditchoom.sansio.PlaceNotRun
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.ReconnectDecide
import com.ditchoom.sansio.ReconnectDecision
import com.ditchoom.sansio.ResetCode
import com.ditchoom.sansio.Seq
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.SessionWatch
import com.ditchoom.sansio.Settle
import com.ditchoom.sansio.Want
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * The kit's session driver: a whole session (`runOn`, ops, milestones, the reconnect plan, close) on a scripted
 * transport and a virtual clock, with the protocol speaking first (as MQTT's CONNECT does). The protocol: on opening it
 * writes `HELLO;`; an op `x` is written `x;`, reaches a milestone when written, and settles when the peer sends `ok;`.
 */
class VirtualTransportTest {
    class Greeter(
        private val session: Session<Unit>,
    ) : Machine {
        private var greeted = false
        val owed = ArrayDeque<Pair<Seq, String>>()
        val sent = ArrayDeque<Seq>()

        override fun onBytes(
            input: Inlet,
            mark: Mark,
            now: Nanos,
        ): Want {
            val b = input.bytes
            while (b.remaining() >= 3) {
                b.readString(3)
                val _ = session.settle(sent.removeFirst(), Outcome(SETTLED))
            }
            return Want.atLeast(3)
        }

        override fun onFlush(
            out: Outlet,
            now: Nanos,
        ): Next {
            val b = out.buffer()
            if (!greeted) {
                if (b.remaining() < 6) return Next.Idle
                b.writeString("HELLO;")
                greeted = true
            }
            while (owed.isNotEmpty() && b.remaining() >= owed.first().second.length + 1) {
                val (seq, text) = owed.removeFirst()
                b.writeString("$text;")
                sent.addLast(seq)
                val _ = session.reach(seq, Outcome(WRITTEN))
            }
            return Next.Idle
        }

        override fun onEnd(
            end: End<*>,
            now: Nanos,
        ) = Unit
    }

    class Greeters : MachineFactory<Unit> {
        val built = ArrayList<Greeter>()

        override fun machine(
            session: Session<Unit>,
            link: LinkAttempt<Unit>,
        ): Machine = Greeter(session).also { built += it }

        override fun verdict(end: End<*>): End<Unit> =
            when (end) {
                is End.ByPeer.Finished<*> -> End.ByPeer.Finished(Unit, end.reason, end.trailers)
                is End.ByPeer.Reset<*> -> End.ByPeer.Reset(Unit, end.reason)
                End.ByUs.Finished -> End.ByUs.Finished
                is End.ByUs.Reset<*> -> End.ByUs.Reset(Unit)
                is End.Failed.Link -> end
                is End.Failed.Bound -> end
                is End.Failed.Protocol<*> -> End.Failed.Protocol.Violation(Unit, end.detail)
            }
    }

    class Say(
        private val greeters: Greeters,
        private val text: String,
    ) : Op() {
        var seq = Seq(-1)
        val log = StringBuilder()

        override fun run(now: Nanos) {
            greeters.built
                .last()
                .owed
                .addLast(seq to text)
        }

        override fun reached(milestone: Outcome) {
            log.append("reached ${milestone.raw};")
        }

        override fun settled(outcome: Outcome) {
            log.append("settled ${outcome.raw};")
        }

        override fun ended(end: End<*>) {
            log.append("ended;")
        }
    }

    private val clock = VirtualClock()
    private val transport = VirtualTransport(clock)
    private val greeters = Greeters()
    private val states = ArrayList<String>()
    private val lost = End.Failed.Link.Lost(EndDetail.None)
    private val everySecond =
        Reconnect.with(
            ReconnectDecide<Unit> { end, _, now ->
                if (end == End.ByUs.Finished) ReconnectDecision.GiveUp else ReconnectDecision.retryAt(Nanos(now.raw + SECOND))
            },
        )

    private fun session(limits: Limits = Limits.Default): Session<Unit> =
        Session(greeters, limits, everySecond, SessionWatch { states += it.toString() })

    private fun Session<Unit>.say(op: Say): String =
        reserve(op, { "full" }, { "ended" }) { seq ->
            op.seq = seq
            submit(seq).toString()
        }

    @Test
    fun aSessionRunsOnTheVirtualTransportAndAWakeRunsTheLinksTurn() {
        val session = session()
        val run = session.startOn(transport)
        assertEquals(1, transport.dials)
        val link = transport.open()
        assertEquals("HELLO;", link.written(), "the opening goes out first")
        val op = Say(greeters, "a")
        assertEquals("Submit.Queued", session.say(op))
        assertEquals("a;", link.written(), "the wake ran the link's turn: no flush by the test")
        assertEquals("reached $WRITTEN;", op.log.toString(), "written is a milestone, not the end")
        link.feed("ok;")
        assertEquals("reached $WRITTEN;settled $SETTLED;", op.log.toString())
        assertFalse(run.isOver)
        assertFailsWith<SessionStillRunning> { run.closed }
    }

    @Test
    fun theReconnectLoopRunsOnTheVirtualClockAndARefusedDialCountsAsAnEnd() {
        val session = session()
        val run = session.startOn(transport)
        transport.open().lose()
        assertEquals(1, transport.dials, "waiting out the plan: no dial yet")
        transport.advance(SECOND - 1)
        assertEquals(1, transport.dials)
        transport.advance(1)
        assertEquals(2, transport.dials)
        transport.refuse(End.Failed.Link.Refused(EndDetail.None, com.ditchoom.sansio.PeerReason.None))
        transport.advance(SECOND)
        assertEquals(3, transport.dials)
        val link = transport.open()
        assertEquals("HELLO;", link.written(), "a new machine speaks first again")
        assertEquals(2, greeters.built.size, "the refused dial built no machine")
        session.close(5.seconds, ResetCode(1))
        assertEquals("", link.written())
        link.end(End.ByUs.Finished)
        assertTrue(run.isOver)
        assertIs<End.ByUs.Finished>(run.closed.last)
        assertEquals(
            listOf(
                "SessionState.Connecting(1)",
                "SessionState.Live(single)",
                "SessionState.Waiting(1s, $lost)",
                "SessionState.Connecting(2)",
                "SessionState.Waiting(1s, End.Failed.Link.Refused(EndDetail.None, PeerReason.None))",
                "SessionState.Connecting(3)",
                "SessionState.Live(single)",
                "SessionState.Closing(5s)",
                "SessionState.Closed(End.ByUs.Finished)",
            ),
            states,
        )
    }

    @Test
    fun aMilestoneAfterTheCallerAbandonedTellsNoOneAndTheSettleStillFreesThePlace() {
        val session = session()
        session.startOn(transport)
        val link = transport.open()
        val _ = link.written()
        val op = Say(greeters, "b")
        link.room(0)
        assertEquals("Submit.Queued", session.say(op))
        assertEquals(Settle.Settled, session.abandon(op.seq))
        link.room(Int.MAX_VALUE)
        assertEquals("b;", link.written())
        link.feed("ok;")
        assertEquals("", op.log.toString(), "an abandoned op is never called")
    }

    @Test
    fun aMilestoneForAPlaceThatNeverRanIsRefusedTypedAndAFreedOneAnswersAlreadySettled() {
        val session = session()
        session.startOn(transport)
        val _ = transport.open().written()
        val op = Say(greeters, "c")
        val seq = session.reserve(op, { error("full") }, { error("ended") }) { it }
        assertFailsWith<PlaceNotRun> { session.reach(seq, Outcome(WRITTEN)) }
        assertEquals(Settle.Settled, session.abandon(seq))
        assertEquals(Settle.AlreadySettled, session.reach(seq, Outcome(WRITTEN)))
        assertEquals(Settle.Superseded, session.reach(Seq(seq.raw + session.slots), Outcome(WRITTEN)))
    }

    @Test
    fun everyHeldPlaceHasItsOwnSlotWithinTheSlotCountAndKeepsIt() {
        for (max in intArrayOf(1, 3, 4, 5, 100)) {
            val session = Session(greeters, Limits.Default.withMaxInFlightOps(max), Reconnect.Never)
            assertTrue(session.slots >= max && session.slots < 2 * max.coerceAtLeast(1) + 1, "slots ${session.slots} for $max")
            repeat(3) { round ->
                val seqs = ArrayList<Seq>()
                repeat(max) { seqs += session.reserve(Say(greeters, "x"), { error("full at $it") }, { error("ended") }) { s -> s } }
                val slots = seqs.map { session.slot(it) }
                assertEquals(max, slots.toSet().size, "round $round: slots $slots")
                assertTrue(slots.all { it in 0 until session.slots })
                assertEquals(slots, seqs.map { session.slot(it) }, "a place keeps its slot")
                seqs.forEach { assertEquals(Settle.Settled, session.abandon(it)) }
            }
        }
    }

    @Test
    fun theKitsRunReportsADialMisuseTyped() {
        assertFailsWith<NoDialWaiting> { transport.open() }
        assertFailsWith<NoLinkOpened> { transport.link }
        session().startOn(transport)
        transport.open().lose()
        assertFailsWith<NoDialWaiting> { transport.refuse(lost) }
    }

    @Test
    fun reconnectNeverAndDefaultFitASessionOfAnyCodeType() {
        fun <C> anyCodes(factory: MachineFactory<C>): List<Session<C>> =
            listOf(Session(factory, Limits.Default, Reconnect.Never), Session(factory, Limits.Default, Reconnect.Default))
        assertEquals(2, anyCodes(greeters).size)
    }

    private companion object {
        const val SECOND = 1_000_000_000L
        const val WRITTEN = 1L
        const val SETTLED = 2L
    }
}
