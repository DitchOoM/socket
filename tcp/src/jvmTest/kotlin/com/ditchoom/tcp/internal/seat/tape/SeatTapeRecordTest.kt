@file:OptIn(com.ditchoom.io.InternalIoApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.tcp.internal.seat.tape

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * `seat tapes record`: runs every scenario against real loopback sockets on this machine and writes its tape under the directory
 * `SEAT_TAPES_RECORD_DIR` names (`tcp/src/commonJvmTest/resources/seat-tapes`, in a folder named for this operating system). A
 * person does this and commits the diff: no test records by itself, and CI never does. Skipped unless the variable is set. Only the
 * synthetic payload of the scenarios goes through the sockets, and the writer's scrubber must find nothing in it.
 */
class SeatTapeRecordTest {
    @Test
    fun recordTheTapesOfThisMachine() {
        val dir = System.getenv("SEAT_TAPES_RECORD_DIR")?.takeIf { it.isNotBlank() } ?: return
        val platform = SeatTapes.platform()
        val commit = System.getenv("SEAT_TAPES_COMMIT")?.takeIf { it.isNotBlank() } ?: error("SEAT_TAPES_COMMIT names the commit the tapes are made from")
        val runtime = "${System.getProperty("os.name")} ${System.getProperty("os.arch")} ${System.getProperty("java.runtime.version")}"
        for (scenario in SeatScenarios.all) {
            val sink = SeatTapeFile.Sink()
            LiveRun.run(scenario, sink)
            val buffer = sink.write(scenario.name, platform, commit, runtime)
            val file = ByteArray(buffer.limit()) { buffer[it] }
            buffer.freeNativeMemory()
            val tape = SeatTapeFile.read(file)
            scenario.needs(tape)?.let { error("${scenario.name} on $platform: $it, so this machine cannot make the tape") }
            val replay = ReplayRun.run(tape, scenario)
            if (!replay.clean) println("tape ${scenario.name}: seat ${tape.seat} app ${tape.app}")
            assertTrue(replay.clean, "${scenario.name} on $platform does not replay what it recorded: ${replay.problems}")
            val out = File(dir, "$platform/${scenario.name}.rec")
            out.parentFile.mkdirs()
            out.writeBytes(file)
            println("seat tape ${scenario.name} ($platform): ${tape.seat.size} channel steps, ${tape.app.size} app steps, ${file.size} bytes")
        }
    }
}
