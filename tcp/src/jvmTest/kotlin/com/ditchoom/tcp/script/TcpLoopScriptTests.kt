package com.ditchoom.tcp.script

import com.ditchoom.io.loop.testkit.script.Calls
import com.ditchoom.io.loop.testkit.script.LoopNumbers
import com.ditchoom.io.loop.testkit.script.LoopScriptContract
import com.ditchoom.io.loop.testkit.script.Others
import com.ditchoom.io.loop.testkit.script.ScriptedLoop

/** TCP's loop with callers that read and write in coroutines. */
class TcpLoopWithCallersScriptTests : LoopScriptContract() {
    override fun loop(): ScriptedLoop = ScriptedTcpLoop(RunsOn.ItsCaller)

    override val today =
        LoopNumbers(
            echo = Calls(waits = 10, reads = 10, writes = 10),
            echoWithTimer = Calls(waits = 10, reads = 10, writes = 10),
            // The answers of a burst are one write, but for the turn a caller gives the others at every 64th call.
            burst = Calls(waits = 10, reads = 10, writes = 15),
            spurious = Calls(waits = 10, reads = 10, emptyReads = 10),
            post = Calls(waits = 10, wakes = 10),
            besideAFlood = Others(reads = 2, writes = 0, bytes = 262_144, turns = 1),
            besideAnAnsweredFlood = Others(reads = 0, writes = 1, bytes = 4_032, turns = 1),
            besideEndlessWork = Others(reads = 0, writes = 0, bytes = 0, turns = 1),
            timerBesideAFlood = Others(reads = 2, writes = 0, bytes = 262_144, turns = 0),
        )
}

/** TCP's loop with receivers that run on it. */
class TcpLoopWithReceiversScriptTests : LoopScriptContract() {
    override fun loop(): ScriptedLoop = ScriptedTcpLoop(RunsOn.TheLoop)

    override val today =
        LoopNumbers(
            echo = Calls(waits = 10, reads = 20, emptyReads = 10, writes = 10),
            echoWithTimer = Calls(waits = 10, reads = 20, emptyReads = 10, writes = 10),
            burst = Calls(waits = 10, reads = 20, emptyReads = 10, writes = 10),
            spurious = Calls(waits = 10, reads = 10, emptyReads = 10),
            post = Calls(waits = 10, wakes = 10),
            besideAFlood = Others(reads = 31, writes = 0, bytes = 4_063_232, turns = 1),
            besideAnAnsweredFlood = Others(reads = 31, writes = 32, bytes = 258_048, turns = 1),
            besideEndlessWork = Others(reads = 0, writes = 0, bytes = 0, turns = 1),
            timerBesideAFlood = Others(reads = 16, writes = 0, bytes = 2_097_152, turns = 0),
        )
}
