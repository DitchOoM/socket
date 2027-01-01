@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose

package com.ditchoom.io.loop.testkit

import com.ditchoom.io.loop.ChannelLoop
import com.ditchoom.io.loop.ChannelSeat
import com.ditchoom.io.loop.LoopRecorder
import com.ditchoom.io.loop.LoopStepKind
import com.ditchoom.io.loop.LoopSteps
import com.ditchoom.io.loop.LoopStopped
import com.ditchoom.io.loop.LoopTask
import com.ditchoom.io.loop.Nanos
import com.ditchoom.io.loop.SocketRef
import com.ditchoom.io.loop.testkit.script.LoopPlayback
import com.ditchoom.io.loop.testkit.script.Played
import com.ditchoom.io.loop.testkit.script.PlayedChannelLoop
import com.ditchoom.io.loop.testkit.script.ScriptedChannelLoop
import com.ditchoom.io.loop.testkit.script.ScriptedSocketChannel
import com.ditchoom.io.loop.testkit.script.ScriptedSystem
import kotlinx.coroutines.Runnable
import java.nio.ByteBuffer
import java.nio.channels.SelectionKey
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** What the JVM's own loop did, over a selector and sockets, is played to it again through a selector that answers from the recording. */
class ChannelLoopPlaybackTests {
    private class Work(
        private val does: (ChannelLoop) -> Unit,
    ) : LoopTask() {
        override fun run(loop: ChannelLoop) = does(loop)

        override fun gone(end: LoopStopped) = Unit
    }

    /** Reads what is there, sets a timer by what it read, and hands the loop work. [late] is what another version of it does otherwise. */
    private class Seat(
        private val loop: ChannelLoop,
        private val channel: ScriptedSocketChannel,
        private val late: Long,
    ) : ChannelSeat {
        private val into = ByteBuffer.allocate(64)

        override fun ready(ops: Int) {
            into.clear()
            while (channel.read(into) > 0) into.clear()
            val _ = loop.port.arm(Nanos(loop.now().value + 3_000_000L + late), Runnable { loop.submit(Work { }) })
            loop.submit(Work { })
        }

        override fun loopStopped(end: LoopStopped) = Unit
    }

    private fun attach(
        channel: ScriptedSocketChannel,
        late: Long = 0L,
    ) = Work { loop -> val _ = loop.attach(SocketRef(channel), SelectionKey.OP_READ, Seat(loop, channel, late)) }

    private fun recorded(): LoopSteps {
        val system = ScriptedSystem(nanosACall = 1_000_000L)
        val recorder = LoopRecorder.whole()
        val on = ScriptedChannelLoop(system, recorder)
        val channels = List(SOCKETS) { on.channel() }
        for (channel in channels) on.loop.submit(attach(channel))
        system.whenIdle { channels.forEach { it.socket.arrive(100) } }
        system.whenIdle { on.loop.submit(Work { }) }
        system.whenIdle {
            channels[1].socket.arrive(10)
            system.afterCall(2) { channels[0].socket.arrive(10) }
        }
        on.run()
        return recorder.read()
    }

    private fun play(
        recording: LoopSteps,
        late: Long = 0L,
        asItStarts: (ChannelLoop) -> Unit = {},
    ): Played {
        lateinit var played: PlayedChannelLoop
        // Their bytes are not in the recording: a socket of the playback has none, and its seat does what it does without them.
        val system = ScriptedSystem(nanosACall = 1L)
        val work = List(SOCKETS) { attach(ScriptedSocketChannel(system.socket()).also { it.configureBlocking(false) }, late) } + Work { }
        val playback =
            LoopPlayback(
                recording,
                work.mapIndexed { i, task ->
                    {
                        if (i == 0) asItStarts(played.loop)
                        played.loop.submit(task)
                    }
                },
            )
        played = PlayedChannelLoop(playback)
        played.run()
        return playback.played()
    }

    @Test
    fun theLoopMakesTheStepsItMade() {
        val recording = recorded()
        val served = recording.steps.count { it.kind === LoopStepKind.SeatServed }
        assertTrue(served >= SOCKETS + 2, "the run to play serves $served")
        repeat(3) { play(recording).let { assertIs<Played.Same>(it, "$it") } }
    }

    /** A loop that runs is listed for the whole process, and whoever reads that list asks each loop its time: that is no step of the one that plays. */
    @Test
    fun anotherThreadThatReadsTheClockAsTheLoopStartsChangesNothing() {
        val played = play(recorded(), asItStarts = { loop -> Thread { val _ = loop.now() }.apply { start() }.join() })
        assertIs<Played.Same>(played, "$played")
    }

    @Test
    fun anotherVersionOfTheSeatIsToldAtItsFirstStepThatIsAnother() {
        val differs = assertIs<Played.Differs>(play(recorded(), late = 7L))
        // The recorded seat's timer fired in this turn and handed the loop work; the other's is not due yet.
        assertSame(LoopStepKind.OwnWork, differs.recorded.kind, "$differs")
        assertEquals(differs.recorded.number, differs.played.number)
    }

    private companion object {
        const val SOCKETS = 3
    }
}
