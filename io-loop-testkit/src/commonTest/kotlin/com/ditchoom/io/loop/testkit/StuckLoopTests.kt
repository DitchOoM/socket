@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.io.loop.testkit

import com.ditchoom.io.GaugeTicket
import com.ditchoom.io.LateLoop
import com.ditchoom.io.LateLoopSink
import com.ditchoom.io.LoopDebt
import com.ditchoom.io.LoopStands
import com.ditchoom.io.LoopStepSeen
import com.ditchoom.io.StuckLoop
import com.ditchoom.io.TurnPart
import com.ditchoom.io.loop.InboxItem
import com.ditchoom.io.loop.LoopPort
import com.ditchoom.io.loop.Nanos
import com.ditchoom.io.loop.NextDue
import com.ditchoom.io.loop.PortWork
import com.ditchoom.io.loop.ReadyTokens
import com.ditchoom.io.loop.SeatNumber
import com.ditchoom.io.loop.SleepPlan
import com.ditchoom.io.loop.WakeCause
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * A stuck loop is told and an idle or a slow one is not. Each test makes the loop's calls of its port itself and stops where the loop is to be
 * held, moves the time of the looks by hand, and has no thread, no sleep and no wall clock.
 */
class StuckLoopTests {
    private val looks = LookSchedule()

    /** The loop's clock is the one the looks are asked for on. */
    private val clock: Long get() = looks.now().raw
    private val told = ArrayList<StuckLoop>()
    private val port = LoopPort(SpinPoller(), {}, Kind, "held", time = { Nanos(clock) }, looks = looks.looks)
    private val ready = ReadyTokens(4)

    private class Task : InboxItem<Task>() {
        override fun self(): Task = this
    }

    private object End

    private object Kind : PortWork<Task, End> {
        override fun run(
            work: Task,
            port: LoopPort<Task, End>,
        ) = Unit

        override fun gone(
            work: Task,
            end: End,
        ) = Unit
    }

    private class Hears(
        private val to: MutableList<StuckLoop>,
    ) : LateLoopSink {
        override fun late(report: LateLoop) = Unit

        override fun stuck(report: StuckLoop) {
            to += report
        }
    }

    private fun observed(): GaugeTicket = port.watch.tell(Hears(told))

    /** Time goes by for the loop and for who looks. */
    private fun pass(seconds: Int) = looks.pass(seconds * SECOND)

    private fun started() = port.started(Nanos(clock))

    /** One whole turn with nothing to do, and the loop sleeps until [due]. */
    private fun turnAndSleep(due: NextDue = NextDue.None) {
        port.fireDue(Nanos(clock))
        val _ = port.runWork()
        port.endPass()
        assertEquals(SleepPlan.Await, port.beginSleep(due))
    }

    /** The wait ends, naming [seats]. */
    private fun waitEnds(vararg seats: Int) {
        port.endSleep()
        ready.clear()
        for (seat in seats) ready.add(seat, READ)
        port.waited(ready, if (seats.isEmpty()) WakeCause.Woken else WakeCause.Readable, Nanos(clock))
    }

    @Test
    fun aLoopThatSleepsAndOwesNothingIsIdleForAsLongAsItLikes() {
        started()
        val _ = observed()
        turnAndSleep()
        pass(seconds = 1_000_000)
        assertEquals(emptyList(), told.map { it.toString() })
        assertEquals(emptyList(), looks.waiting, "an idle loop is looked at no more: nothing wakes an app for it")
    }

    @Test
    fun aLoopThatSleepsWithATimerFarAwayIsLookedAtAfterThatTimeAndNotBefore() {
        started()
        val _ = observed()
        turnAndSleep(NextDue.at(3_600 * SECOND))
        pass(seconds = 2)
        assertEquals(listOf(3_601 * SECOND), looks.waiting)
        pass(seconds = 3_000)
        assertTrue(told.isEmpty())
    }

    @Test
    fun aLoopTheKernelDoesNotReturnFromItsWaitAtItsTimeIsTold() {
        started()
        val _ = observed()
        turnAndSleep(NextDue.at(5 * SECOND))
        pass(seconds = 20)
        val stuck = told.single()
        assertEquals(LoopStands.InKernel, stuck.stands)
        assertIs<LoopDebt.Deadline>(stuck.owes.first)
        assertEquals("held", stuck.loop)
        assertTrue(stuck.still >= 1.seconds)
        assertIs<LoopStepSeen.WaitBegan>(stuck.steps.last(), "${stuck.steps}")
    }

    @Test
    fun aLoopThatSleepsOnWorkHandedToItIsTold() {
        started()
        val _ = observed()
        turnAndSleep()
        pass(seconds = 100)
        // Its poller is woken, and the loop does not come back.
        port.submit(Task())
        pass(seconds = 3)
        val stuck = told.single()
        assertEquals(LoopStands.InKernel, stuck.stands)
        assertEquals(listOf<LoopDebt>(LoopDebt.Work), stuck.owes.all)
    }

    @Test
    fun aLoopThatASeatsCodeHoldsIsToldWithTheSeatAndWhatWaitsBehindIt() {
        started()
        val _ = observed()
        turnAndSleep()
        // Long enough that nobody looks at it any more: only the wait's end asks for the next look.
        pass(seconds = 100)
        waitEnds(11, 12, 13)
        port.passBegan(Nanos(clock))
        port.serves(SeatNumber.of(11), READ, waiting = 2)
        // The code of seat 11 never returns; meanwhile another thread hands something over.
        port.submit(Task())
        pass(seconds = 3)
        val stuck = told.single()
        assertEquals(TurnPart.Serving(11), assertIs<LoopStands.InTurn>(stuck.stands).part)
        assertEquals(listOf(LoopDebt.Turn, LoopDebt.Seats(2), LoopDebt.Work), stuck.owes.all)
        assertEquals(11, assertIs<LoopStepSeen.SeatServed>(stuck.steps.last(), "${stuck.steps}").seat)
    }

    @Test
    fun aLoopThatAnItemOfWorkHoldsIsTold() {
        started()
        val _ = observed()
        var during = {}
        val held =
            LoopPort(
                SpinPoller(),
                {},
                object : PortWork<Task, End> {
                    override fun run(
                        work: Task,
                        port: LoopPort<Task, End>,
                    ) = during()

                    override fun gone(
                        work: Task,
                        end: End,
                    ) = Unit
                },
                time = { Nanos(clock) },
                looks = looks.looks,
            )
        val _ = held.watch.tell(Hears(told))
        held.started(Nanos(clock))
        held.submit(Task())
        during = { pass(seconds = 3) }
        held.fireDue(Nanos(clock))
        val _ = held.runWork()
        assertEquals(TurnPart.Work, assertIs<LoopStands.InTurn>(told.single().stands).part)
    }

    @Test
    fun aLongTurnThatServesOneSeatAfterAnotherIsLateAndNotStuck() {
        started()
        val _ = observed()
        turnAndSleep()
        waitEnds(*IntArray(60) { it })
        port.passBegan(Nanos(clock))
        repeat(60) {
            port.serves(SeatNumber.of(it), READ, waiting = 59 - it)
            pass(seconds = 1)
        }
        assertEquals(emptyList(), told.map { it.toString() })
    }

    @Test
    fun aMachineThatStoodStillSaysNothingOfItsLoop() {
        started()
        val _ = observed()
        turnAndSleep()
        port.submit(Task())
        pass(seconds = 1)
        // The lid is closed for an hour with the loop on its way to the work.
        looks.standStill(3_600 * SECOND)
        assertEquals(emptyList(), told.map { it.toString() }, "the look came late itself: it is a first look")
        // And the loop still does not come back, with the machine running.
        pass(seconds = 1)
        assertEquals(1, told.size)
    }

    @Test
    fun aStallIsToldOnceToEachWhoListensAlsoToOneWhoComesLater() {
        started()
        val first = ArrayList<StuckLoop>()
        val later = ArrayList<StuckLoop>()
        val _ = port.watch.tell(Hears(first))
        turnAndSleep()
        port.submit(Task())
        pass(seconds = 60)
        assertEquals(1, first.size)
        assertEquals(emptyList(), looks.waiting, "a loop that is known to be stuck is not looked at every second")
        val _ = port.watch.tell(Hears(later))
        pass(seconds = 60)
        assertEquals(1, later.size, "a connection that joins a stuck loop hears of it")
        assertEquals(1, first.size)
    }

    @Test
    fun aLoopThatComesBackAndStopsAgainIsToldAgain() {
        started()
        val _ = observed()
        turnAndSleep()
        port.submit(Task())
        pass(seconds = 5)
        waitEnds()
        turnAndSleep()
        pass(seconds = 5)
        assertEquals(1, told.size)
        port.submit(Task())
        pass(seconds = 5)
        assertEquals(2, told.size)
    }

    @Test
    fun nobodyListensAndNoLookIsAskedFor() {
        started()
        turnAndSleep()
        port.submit(Task())
        assertEquals(emptyList(), looks.waiting)
        val ticket = observed()
        assertEquals(1, looks.waiting.size)
        ticket.stopped()
        pass(seconds = 60)
        assertEquals(emptyList(), told.map { it.toString() }, "who left hears nothing")
        assertEquals(emptyList(), looks.waiting)
    }

    @Test
    fun aBusyLoopHasOneLookAtATimeHoweverOftenItTurns() {
        started()
        val _ = observed()
        repeat(1_000) {
            turnAndSleep(NextDue.at(clock + SECOND))
            waitEnds(1)
            assertEquals(1, looks.waiting.size)
        }
        assertTrue(told.isEmpty())
    }

    /** Most of many listeners leave: the rest still hear, each once. */
    @Test
    fun whoStaysHearsWhenTheOthersLeft() {
        started()
        val stay = ArrayList<StuckLoop>()
        val tickets = List(100) { port.watch.tell(Hears(told)) }
        val _ = port.watch.tell(Hears(stay))
        tickets.forEach { it.stopped() }
        turnAndSleep()
        port.submit(Task())
        pass(seconds = 5)
        assertEquals(1, stay.size)
        assertEquals(0, told.size)
    }

    private companion object {
        const val SECOND = 1_000_000_000L
        const val READ = 1
    }
}
