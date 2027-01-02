@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
@file:OptIn(
    com.ditchoom.io.InternalIoApi::class,
    com.ditchoom.transport.InternalSocketApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
)

package com.ditchoom.tcp.script

import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.io.LoopDebt
import com.ditchoom.io.LoopStands
import com.ditchoom.io.LoopStepSeen
import com.ditchoom.io.LoopStuck
import com.ditchoom.io.TurnPart
import com.ditchoom.io.decode.DecodeCost
import com.ditchoom.io.loop.testkit.LookSchedule
import com.ditchoom.io.loop.testkit.script.ScriptedLoop
import com.ditchoom.sansio.Level
import com.ditchoom.sansio.Observed
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.WhenFull
import com.ditchoom.sansio.Where
import com.ditchoom.tcp.Tcp
import com.ditchoom.tcp.Tick
import com.ditchoom.tcp.TickCodec
import com.ditchoom.tcp.asTestConnection
import com.ditchoom.tcp.receiveFrames
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** TCP's loop on the JVM is held on purpose by one connection's callback, and looked at while it is: every observed connection on it is told, once. */
class TcpLoopStuckTests {
    private val looks = LookSchedule()
    private val rig = ScriptedTcpLoop(RunsOn.TheLoop, looks.looks)
    private val recorder = Recorder(1.MiB, WhenFull.DropOldest)

    private fun observed(name: String): ScriptedTcpConnection {
        val config = rig.config.observe(Tcp.Warning, recorder)
        return rig.connect(config).also { it.itsReads.observe(config.watch, Where.Link(name), Tcp) }
    }

    private fun stuck(): List<LoopStuck> =
        recorder
            .recording()
            .of(Tcp)
            .map { it.fact }
            .filterIsInstance<LoopStuck>()

    @Test
    fun aLoopThatACallbackHoldsIsToldToEveryObservedConnectionOnItAndAnIdleOneIsNot() {
        val holds = observed("tcp#1")
        val beside = observed("tcp#2")
        val left = observed("tcp#3")
        val codec = TickCodec(WireSize.exact(ScriptedLoop.MESSAGE.bytes), DecodeCost.Parse)
        val _ = holds.asTestConnection().receiveFrames(codec) { _: Tick, _ -> looks.pass(A_MINUTE) }
        val _ = beside.asTestConnection().receiveFrames(codec) { _: Tick, _ -> }
        rig.system.whenIdle {
            looks.pass(AN_HOUR)
            assertEquals(0, stuck().size, "the loop sleeps and owes nothing")
            left.abort()
        }
        rig.system.whenIdle {
            holds.channel.socket.arrive(ScriptedLoop.MESSAGE)
            beside.channel.socket.arrive(ScriptedLoop.MESSAGE)
        }
        rig.run()
        val facts = stuck()
        assertEquals(setOf(Where.Link("tcp#1"), Where.Link("tcp#2")), facts.map { it.at }.toSet(), "a connection that ended hears nothing")
        assertEquals(2, facts.size, "each once")
        val report = facts.first().report
        assertEquals(Level.Problem, facts.first().level)
        assertIs<TurnPart.Serving>(assertIs<LoopStands.InTurn>(report.stands).part)
        assertEquals(listOf(LoopDebt.Turn, LoopDebt.Seats(1)), report.owes.all)
        assertIs<LoopStepSeen.SeatServed>(report.steps.last(), "${report.steps}")
        // What an app's observer does with it: the fact is a LoopStuck to a `when`, whichever layer told it.
        val told: Observed = facts.first()
        val named =
            when (told) {
                is LoopStuck -> "stuck ${told.report.loop}"
                else -> "something else"
            }
        assertTrue(named.startsWith("stuck "), named)
    }

    private companion object {
        const val A_MINUTE = 60_000_000_000L
        const val AN_HOUR = 60 * A_MINUTE
    }
}
