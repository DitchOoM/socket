@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose

package com.ditchoom.quic.quiche.core.loop

import com.ditchoom.io.loop.testkit.script.Calls
import com.ditchoom.io.loop.testkit.script.Conduct
import com.ditchoom.io.loop.testkit.script.LoopNumbers
import com.ditchoom.io.loop.testkit.script.LoopScriptContract
import com.ditchoom.io.loop.testkit.script.Others
import com.ditchoom.io.loop.testkit.script.ScriptedLoop
import com.ditchoom.io.loop.testkit.script.Waited
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** QUIC's loop. */
class QuicLoopScriptTests : LoopScriptContract() {
    override fun loop(): ScriptedLoop = ScriptedQuicLoop()

    override val today =
        LoopNumbers(
            echo = Calls(waits = 10, reads = 10, writes = 10),
            echoWithTimer = Calls(waits = 10, reads = 10, writes = 10),
            burst = Calls(waits = 10, reads = 10, writes = 10),
            spurious = Calls(waits = 10, reads = 10, emptyReads = 10),
            post = Calls(waits = 10, wakes = 10),
            besideAFlood = Others(reads = 3, writes = 0, bytes = 12_288, turns = 1),
            besideAnAnsweredFlood = Others(reads = 3, writes = 4, bytes = 20_480, turns = 1),
            besideEndlessWork = Others(reads = 0, writes = 0, bytes = 0, turns = 1),
            timerBesideAFlood = Others(reads = 1, writes = 0, bytes = 4_096, turns = 1),
        )
}

/** More sockets ready at once than the loop's list of ready ones holds. */
class QuicLoopManyReadyScriptTests {
    /** [floods] connections that are sent to without end, and one that has a message: what the others get while it waits. */
    private fun oneBeside(
        floods: Int,
        mostAWait: Int,
    ): Waited {
        val loop = ScriptedQuicLoop(mostAWait)
        val busy = List(floods) { loop.connection(Conduct.Takes) }
        val quiet = loop.connection(Conduct.Answers)
        val system = loop.system
        system.whenIdle {
            system.begin()
            busy.forEach { it.flood() }
            quiet.arrive(ScriptedLoop.MESSAGE)
            system.overAfter(floods * PASSES * READS_A_PASS)
        }
        loop.run()
        return system.waited(quiet).single()
    }

    /** Our own poller reports as many as the list holds, and the rest first the next time. */
    @Test
    fun withOurPollerEverybodyIsServed() {
        val _ = assertIs<Waited.Served>(oneBeside(LIST, ScriptedQuicLoop.NATIVE_POLLER))
    }

    /** The JDK's selector reports up to 1,024, in the same order every time: the loop reads them all in one pass, however many its list held before. */
    @Test
    fun withTheJdksSelectorEverybodyIsServedInTheirFirstPass() {
        val others = assertIs<Waited.Served>(oneBeside(LIST, ScriptedQuicLoop.JDK_SELECTOR)).others
        assertTrue(others.reads <= LIST * READS_A_PASS, "one pass over the others: $others")
        assertEquals(0, others.turns, "no wait before its turn: $others")
    }

    private companion object {
        /** `Loop.READY_TOKENS`. */
        const val LIST = 256
        const val PASSES = 5
        const val READS_A_PASS = 2
    }
}
