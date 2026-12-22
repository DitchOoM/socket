@file:OptIn(com.ditchoom.io.InternalIoApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.tcp.internal.seat.tape

import org.junit.Assume
import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * `./gradlew replayRecording -Pfile=<a seat tape (.rec)>` plays that one tape here (gradle/failure-evidence.gradle.kts adds this file to
 * `:tcp`'s tests only where the seat tapes exist); any other run skips it.
 *
 * The tape names its scenario on its `case seat-tape <scenario>/<platform>` line. It is played into the real seat exactly as
 * [SeatTapeReplayTests] plays the committed ones: the calls the seat makes on its channel must be the tape's, in its order, with its bytes,
 * and the app above the seat must see what it saw. What it reproduces of a red run: the seat's decisions for that channel history. What it
 * cannot: the kernel, and thread races between the loop and the callers.
 */
class KeptSeatTapeReplayTests {
    @Test
    fun theKeptSeatTapePlays() {
        val path = System.getProperty("core.replay.file").orEmpty()
        Assume.assumeTrue("no tape was given (-Pfile=<path>)", path.endsWith(".rec"))
        val bytes = File(path).readBytes()
        val head = bytes.copyOfRange(0, minOf(bytes.size, 4096)).decodeToString()
        val case = Regex("(?m)^case seat-tape (.+)/(.+)$").find(head)
        Assume.assumeTrue("$path is not a seat tape (no `case seat-tape <scenario>/<platform>` line)", case != null)
        val (name, platform) = case!!.destructured
        val scenario =
            SeatScenarios.all.firstOrNull { it.name == name }
                ?: error("a tape of the scenario $name, which this checkout does not know: ${SeatScenarios.all.map { it.name }}")
        val tape = SeatTapeFile.read(bytes)
        scenario.needs(tape)?.let { error("the tape is not the scenario $name: $it") }
        val result = ReplayRun.run(tape, scenario)
        println("REPLAY RESULT ${if (result.clean) "same" else "DIFFERENT"} (seat tape $name recorded on $platform): ${result.problems}")
        val marker = System.getProperty("core.replay.marker").orEmpty()
        if (marker.isNotEmpty()) File(marker).also { it.parentFile.mkdirs() }.writeText("played seat tape\n")
        assertTrue(result.clean, "the seat left the tape: ${result.problems}")
    }
}
