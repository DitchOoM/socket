package com.ditchoom.udp.script

import com.ditchoom.io.loop.testkit.script.Calls
import com.ditchoom.io.loop.testkit.script.LoopNumbers
import com.ditchoom.io.loop.testkit.script.LoopScriptContract
import com.ditchoom.io.loop.testkit.script.Others
import com.ditchoom.io.loop.testkit.script.ScriptedLoop

/** UDP's shared loop. */
class LinkLoopScriptTests : LoopScriptContract() {
    override fun loop(): ScriptedLoop = ScriptedLinkLoop()

    /** A turn whose machine owes answers goes round up to 8 times, and each round reads the link up to 16 times. */
    override val longestAnsweringTurn = 300

    override val today =
        LoopNumbers(
            echo = Calls(waits = 10, reads = 20, emptyReads = 10, writes = 10),
            echoWithTimer = Calls(waits = 10, reads = 20, emptyReads = 10, writes = 10),
            burst = Calls(waits = 10, reads = 30, emptyReads = 10, writes = 10),
            spurious = Calls(waits = 10, reads = 10, emptyReads = 10),
            post = Calls(waits = 10, reads = 10, emptyReads = 10, wakes = 10),
            besideAFlood = Others(reads = 31, writes = 0, bytes = 31_744, turns = 1),
            besideAnAnsweredFlood = Others(reads = 31, writes = 2, bytes = 33_792, turns = 1),
            besideEndlessWork = Others(reads = 0, writes = 1, bytes = 1, turns = 0),
            timerBesideAFlood = Others(reads = 31, writes = 0, bytes = 31_744, turns = 1),
        )
}
