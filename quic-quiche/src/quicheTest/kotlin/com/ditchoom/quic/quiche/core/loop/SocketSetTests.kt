package com.ditchoom.quic.quiche.core.loop

import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.core.udp.Arrivals
import com.ditchoom.quic.quiche.core.udp.ArrivedOn
import com.ditchoom.quic.quiche.core.udp.OpenRefused
import com.ditchoom.quic.quiche.core.udp.PlannerAnswer
import com.ditchoom.quic.quiche.core.udp.PlannerAsk
import com.ditchoom.quic.quiche.core.udp.Retired
import com.ditchoom.quic.quiche.core.udp.SharedOnly
import com.ditchoom.quic.quiche.core.udp.Sibling
import com.ditchoom.quic.quiche.core.udp.SiblingHome
import com.ditchoom.quic.quiche.core.udp.Siblings
import com.ditchoom.quic.quiche.core.udp.SocketBounds
import com.ditchoom.quic.quiche.core.udp.SocketChoice
import com.ditchoom.quic.quiche.core.udp.SocketMaker
import com.ditchoom.quic.quiche.core.udp.SocketPlanner
import com.ditchoom.quic.quiche.core.udp.SocketScope
import com.ditchoom.quic.quiche.core.udp.SocketTicket
import com.ditchoom.quic.quiche.core.udp.UnknownHostAddresses
import com.ditchoom.quic.quiche.core.udp.Watch
import com.ditchoom.quic.quiche.core.udp.plannerFor
import com.ditchoom.transport.loop.Nanos
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame

/** [SocketSet]: the one place a planner's asks are acted on, over a scripted planner and a recording maker. */
class SocketSetTests {
    private val now = Nanos(1_000)
    private val wildcard = PathKey(6, 443, 0L, 0L)
    private val tuple = SocketScope.Tuple(PathKey(6, 443, 0L, 1L), PathKey(6, 50_000, 0L, 9L))

    @Test
    fun sharedOnlyAsksNothingAndTheSetStaysEmpty() {
        val maker = RecordingMaker()
        val set = SocketSet(SharedOnly, maker)
        set.plan(now, NoHome)
        set.leave(NoHome)
        assertEquals(0, set.size)
        assertEquals(emptyList(), maker.events)
    }

    @Test
    fun anOpenedSocketIsHeldAndTheLeaveRetiresIt() {
        val maker = RecordingMaker()
        val planner = ScriptedPlanner(PlannerAsk.Open(tuple, SocketTicket.FIRST))
        val set = SocketSet(planner, maker)
        set.plan(now, NoHome)
        assertEquals(1, set.size)
        assertEquals(SocketTicket.of(1, 0), assertIs<PlannerAnswer.Opened>(planner.answers.single()).ticket)
        set.leave(NoHome)
        assertEquals(listOf("open", "retire ${SocketTicket.of(1, 0).value}"), maker.events)
        assertEquals(0, set.size)
    }

    @Test
    fun aRefusedOpenHoldsNothingAndThePlannerHearsWhy() {
        val planner = ScriptedPlanner(PlannerAsk.Open(tuple, SocketTicket.FIRST))
        val set = SocketSet(planner, SocketMaker.None)
        set.plan(now, NoHome)
        assertEquals(0, set.size)
        assertSame(OpenRefused.NoSiblings, assertIs<PlannerAnswer.Refused>(planner.answers.single()).why)
    }

    @Test
    fun aRetireAskRetiresOnlyASocketTheSetHolds() {
        val maker = RecordingMaker()
        val opened = SocketTicket.of(1, 0)
        val planner =
            ScriptedPlanner(
                PlannerAsk.Open(tuple, SocketTicket.FIRST),
                PlannerAsk.Retire(SocketTicket.of(2, 0), Retired.Idle),
                PlannerAsk.Retire(opened, Retired.Lingered),
            )
        val set = SocketSet(planner, maker)
        set.plan(now, NoHome)
        assertEquals(listOf("open", "retire ${opened.value}"), maker.events)
        assertEquals(0, set.size)
        assertEquals(3, planner.answers.size, "every ask is answered")
    }

    @Test
    fun aPlannerThatNeverStopsAskingIsCutAtTheBoundAndThePassEnds() {
        val planner = ScriptedPlanner(*Array(40) { PlannerAsk.Retire(SocketTicket.of(1, 0), Retired.Idle) })
        SocketSet(planner, RecordingMaker()).plan(now, NoHome)
        assertEquals(16, planner.answers.size, "the rest wait for the next pass")
    }

    @Test
    fun thePlatformsChoiceIsSharedOnlyAndANamedOneIsBuiltWithTheBounds() {
        assertSame(SharedOnly, plannerFor(Siblings.None, wildcard, SocketChoice.Platform, SocketBounds.Default, UnknownHostAddresses))
        var seen: SocketBounds? = null
        val named = ScriptedPlanner()
        assertSame(
            named,
            plannerFor(
                Siblings.None,
                wildcard,
                SocketChoice.Named {
                    seen = it
                    named
                },
                SocketBounds.Default,
                UnknownHostAddresses,
            ),
        )
        assertSame(SocketBounds.Default, seen)
    }
}

/** Opens each socket into the next slot, and records what it was asked. */
private class RecordingMaker : SocketMaker {
    val events = ArrayList<String>()
    private var next = 1

    override fun open(
        scope: SocketScope,
        parent: SocketTicket,
        home: SiblingHome,
    ): PlannerAnswer.ToOpen {
        events.add("open")
        return PlannerAnswer.Opened(SocketTicket.of(next++, 0))
    }

    override fun retire(
        ticket: SocketTicket,
        home: SiblingHome,
    ) {
        events.add("retire ${ticket.value}")
    }
}

/** A home for makers that watch nothing. */
internal object NoHome : SiblingHome {
    override fun watch(sibling: Sibling): Watch = Watch.Watched

    override fun unwatch(sibling: Sibling) = Unit
}

/** Asks [asks] in order, then nothing, and keeps every answer. */
private class ScriptedPlanner(
    vararg asks: PlannerAsk.Act,
) : SocketPlanner {
    override val arrivals: Arrivals get() = Arrivals.Unheard

    private val waiting = ArrayDeque(asks.toList())
    val answers = ArrayList<PlannerAnswer>()

    override fun arrived(
        on: SocketScope,
        to: ArrivedOn,
        from: PathKey,
        now: Nanos,
    ) = Unit

    override fun validated(
        tuple: SocketScope.Tuple,
        now: Nanos,
    ) = Unit

    override fun gone(
        tuple: SocketScope.Tuple,
        now: Nanos,
    ) = Unit

    override fun next(now: Nanos): PlannerAsk = waiting.removeFirstOrNull() ?: PlannerAsk.Nothing

    override fun answered(
        ask: PlannerAsk.Act,
        answer: PlannerAnswer,
        now: Nanos,
    ) {
        answers.add(answer)
    }
}
