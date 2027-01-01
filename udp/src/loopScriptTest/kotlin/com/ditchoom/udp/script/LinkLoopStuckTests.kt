@file:OptIn(ExperimentalSansIoApi::class, InternalIoApi::class)

package com.ditchoom.udp.script

import com.ditchoom.buffer.MiB
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.LoopDebt
import com.ditchoom.io.LoopStands
import com.ditchoom.io.StuckLoopFact
import com.ditchoom.io.TurnPart
import com.ditchoom.io.datagram.DatagramLayer
import com.ditchoom.io.datagram.HostOptions
import com.ditchoom.io.loop.testkit.LookSchedule
import com.ditchoom.io.loop.testkit.script.Conduct
import com.ditchoom.sansio.DrainStart
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Level
import com.ditchoom.sansio.Observation
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.WhenFull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** UDP's shared loop is held on purpose by a command, and looked at while it is: each machine's observer on it is told, once. */
class LinkLoopStuckTests {
    private val looks = LookSchedule()
    private val recorder = Recorder(1.MiB, WhenFull.DropOldest)
    private val watch =
        Watch.of(
            listOf(Observation.Kept(DatagramLayer.Warning, recorder)),
            DrainStart { throw UnsupportedOperationException("nothing is delivered live") },
            looks,
        )
    private val rig = ScriptedLinkLoop(looks = looks.looks, options = HostOptions.Default.withWatch(watch))

    private fun stuck(): List<StuckLoopFact> =
        recorder
            .recording()
            .of(DatagramLayer)
            .map { it.fact }
            .filterIsInstance<StuckLoopFact>()

    @Test
    fun aLoopThatACommandHoldsIsToldToEachMachineOnItAndAnIdleOneIsNot() {
        repeat(MACHINES) { rig.connection(Conduct.Takes) }
        rig.system.whenIdle {
            looks.pass(AN_HOUR)
            assertEquals(0, stuck().size, "the loop sleeps and owes nothing")
            rig.post { looks.pass(A_MINUTE) }
        }
        rig.run()
        val facts = stuck()
        assertEquals(MACHINES, facts.size, "$facts")
        for (fact in facts) {
            assertEquals(Level.Problem, fact.level)
            assertEquals(LoopDebt.Turn, fact.report.owes.first)
            assertEquals(TurnPart.Work, assertIs<LoopStands.InTurn>(fact.report.stands).part)
            assertTrue("work-taken" in fact.toString(), "$fact")
        }
    }

    private companion object {
        const val MACHINES = 2
        const val A_MINUTE = 60_000_000_000L
        const val AN_HOUR = 60 * A_MINUTE
    }
}
