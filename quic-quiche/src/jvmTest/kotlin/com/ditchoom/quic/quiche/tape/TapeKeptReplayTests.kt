package com.ditchoom.quic.quiche.tape

import org.junit.Assume
import java.io.File
import kotlin.test.Test
import kotlin.test.fail

/**
 * `./gradlew replayRecording -Pfile=<a .tape-N.qtape of a failed QUIC test>` runs that test again here, with the core answered from the
 * tape instead of from quiche; every other run skips it (gradle/failure-evidence.gradle.kts).
 *
 * The test's own body runs as it was written (its link, its clock, its writes and reads), on its one thread. What quiche answered to
 * each call comes from the tape, and the ids, tokens and keys the core draws are swapped for the tape's by order, so the datagrams the
 * two ends hand each other carry the ids each end expects. The verdict is one line:
 *
 * ```
 * REPLAY RESULT same                      the same failure again: the core asked for what the tape holds, and the test failed as it did
 * REPLAY RESULT DIFFERENT at call 4812    the core asked for something else than the tape holds there (named), or stopped early
 * REPLAY RESULT followed, no failure      every call matched and the test passed: on the code that failed, the cause is outside the tape;
 *                                         on changed code, the change mends the failure without another call on quiche, a socket or the clock
 * ```
 *
 * A tape that was cut at its cap is followed to the cut: `REPLAY RESULT followed to the cut at call N`, with how many later calls it lost.
 * A tape that two threads wrote at once is refused by name: [TapeData.refusal].
 */
class TapeKeptReplayTests {
    @Test
    fun theKeptTapeReplays() {
        val path = System.getProperty("core.replay.file").orEmpty()
        Assume.assumeTrue("no recording was given (-Pfile=<path>)", path.endsWith(".qtape"))
        val data = TapeData.decode(File(path).readBytes())
        val name = File(path).name
        val refusal = data.refusal()
        if (refusal.isNotEmpty()) {
            println("REPLAY RESULT refused ($name): $refusal")
            fail("the tape cannot be replayed: $refusal")
        }
        val played = TapeReplay.play(data)
        val test = "${data.header["class"]}.${data.header["method"]}"
        println("REPLAY RESULT ${played.verdict} ($name: $test, ${played.asked} of ${played.held} calls asked for)")
        val marker = System.getProperty("core.replay.marker").orEmpty()
        if (marker.isNotEmpty()) File(marker).also { it.parentFile.mkdirs() }.writeText("played quic tape\n")
        if (played.verdict.startsWith("DIFFERENT")) fail(played.verdict)
    }
}
