@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose

package com.ditchoom.io.loop.testkit

import com.ditchoom.io.loop.AfterPass
import com.ditchoom.io.loop.InboxItem
import com.ditchoom.io.loop.LoopPass
import com.ditchoom.io.loop.LoopPort
import com.ditchoom.io.loop.LoopRecorder
import com.ditchoom.io.loop.LoopStepKind
import com.ditchoom.io.loop.LoopSteps
import com.ditchoom.io.loop.LoopTime
import com.ditchoom.io.loop.Nanos
import com.ditchoom.io.loop.NextDue
import com.ditchoom.io.loop.Poller
import com.ditchoom.io.loop.PollingDriver
import com.ditchoom.io.loop.PortWork
import com.ditchoom.io.loop.ReadyTokens
import com.ditchoom.io.loop.testkit.script.LoopPlayback
import com.ditchoom.io.loop.testkit.script.PartOfARecording
import com.ditchoom.io.loop.testkit.script.Played
import com.ditchoom.io.loop.testkit.script.ScriptedPoller
import com.ditchoom.io.loop.testkit.script.ScriptedSystem
import kotlinx.coroutines.Runnable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** What a loop did is played to the same loop again: the same steps, at the same times. A loop that does something else is told from it. */
class LoopPlaybackTests {
    private class Task(
        val run: () -> Unit,
    ) : InboxItem<Task>() {
        override fun self(): Task = this
    }

    private object End

    /** A loop over the production port and driver. What [served] does is its application. */
    private class SmallLoop(
        poller: Poller,
        clock: LoopTime,
        recorder: LoopRecorder,
        private val served: SmallLoop.(Int) -> Unit,
    ) : LoopPass {
        private val ready = ReadyTokens(4)
        val time = recorder.noting(clock)
        val port: LoopPort<Task, End> =
            LoopPort(
                poller,
                {},
                object : PortWork<Task, End> {
                    override fun run(
                        work: Task,
                        port: LoopPort<Task, End>,
                    ) = work.run()

                    override fun gone(
                        work: Task,
                        end: End,
                    ) = Unit
                },
                time = time,
                recorder = recorder,
            )
        private val driver = PollingDriver(poller, port, time, ready)

        fun submit(run: () -> Unit) = port.submit(Task(run))

        override fun pass(now: Nanos): NextDue {
            port.fireDue(now)
            for (i in 0 until ready.count) served(ready.tokenAt(i))
            ready.clear()
            val _ = port.runWork()
            port.endPass()
            return port.nextDue(now)
        }

        override fun passed(
            began: Nanos,
            ended: Nanos,
        ) = AfterPass.Wait

        override fun failed(failure: Throwable) = Unit

        fun run() = driver.drive(this)
    }

    /** News of seat [token]: a timer, and work the loop hands itself. */
    private val application: SmallLoop.(Int) -> Unit = { token ->
        val _ = port.arm(Nanos(time.now().value + 500L * token), Runnable { submit { } })
        submit { }
    }

    /** A run with readiness, timers, work that finds the loop asleep and work that comes as it is about to sleep. */
    private fun recorded(): LoopSteps {
        val system = ScriptedSystem(nanosACall = 10L)
        val poller = ScriptedPoller(system)
        val recorder = LoopRecorder.whole()
        var atTheNextReading: () -> Unit = {}
        val clock =
            LoopTime {
                val due = atTheNextReading
                atTheNextReading = {}
                due()
                system.now
            }
        val loop =
            SmallLoop(poller, clock, recorder) { token ->
                sockets.getValue(token).read(MUCH).let { }
                application(token)
            }
        for (token in 1..3) sockets[token] = poller.socket().also { val _ = poller.add(it.ref, token) }
        for (token in 1..3) system.whenIdle { sockets.getValue(token).arrive(1) }
        system.whenIdle {
            recorder.asAnother { loop.submit { } }
            // As another thread's: it lands after the loop took its work and before it sleeps, at the one reading between the two.
            recorder.asAnother { loop.submit { atTheNextReading = { recorder.asAnother { loop.submit { } } } } }
        }
        loop.run()
        return recorder.read()
    }

    private val sockets = HashMap<Int, com.ditchoom.io.loop.testkit.script.ScriptedSocket>()

    private fun play(
        recording: LoopSteps,
        does: SmallLoop.(Int) -> Unit,
    ): Played {
        lateinit var loop: SmallLoop
        val playback = LoopPlayback(recording, List(HANDED_OVER) { { loop.submit { } } })
        loop = SmallLoop(playback, playback, playback.recorder, does)
        loop.run()
        return playback.played()
    }

    @Test
    fun theLoopMakesTheStepsItMade() {
        val recording = recorded()
        val kinds = recording.steps.map { it.kind }.toSet()
        for (kind in listOf(LoopStepKind.SeatReady, LoopStepKind.WorkRan, LoopStepKind.WaitBegan, LoopStepKind.LookBegan)) {
            assertTrue(kind in kinds, "the run to play has no $kind: ${recording.steps}")
        }
        repeat(3) { assertIs<Played.Same>(play(recording, application), "${play(recording, application)}") }
    }

    /** The application arms its timers one nanosecond later: the first wait that is asked for with another time is where the two part. */
    @Test
    fun aLoopThatDoesSomethingElseIsToldAtTheStepWhereItDoes() {
        val recording = recorded()
        val played =
            play(recording) { token ->
                val _ = port.arm(Nanos(time.now().value + 500L * token + 1), Runnable { submit { } })
                submit { }
            }
        val differs = assertIs<Played.Differs>(played)
        assertEquals(differs.recorded.argument + 1, differs.played.argument)
        assertEquals(differs.recorded.number, differs.played.number)
    }

    @Test
    fun theLastStepsOfALoopAreNoRecordingToPlay() {
        val recorder = LoopRecorder.whole(doublings = 1)
        recorder.loopStarted(Nanos(0))
        repeat(2) { recorder.loopStopped() }
        assertFailsWith<PartOfARecording> { LoopPlayback(recorder.read()) }
    }

    private companion object {
        const val MUCH = 100L
        const val HANDED_OVER = 3
    }
}
