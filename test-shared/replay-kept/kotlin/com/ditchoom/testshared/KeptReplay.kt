package com.ditchoom.testshared

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.file.path.FilePath
import com.ditchoom.outcome.getOrElse
import com.ditchoom.sansio.Protocol
import com.ditchoom.sansio.testkit.ReplayResult
import com.ditchoom.sansio.testkit.replayTest
import com.ditchoom.testkit.flight.recordingFile
import org.junit.Assume
import java.io.File

/**
 * The one test body of `./gradlew replayRecording -Pfile=<recording>` (gradle/failure-evidence.gradle.kts): a module that plays a protocol
 * lists a test class that calls [play] with that protocol, and the task runs it with `core.replay.file`. The recording names the protocols
 * that can play it (its `connection <protocol> at <where>` lines, which every recording a test wrote has), so the module whose protocol is
 * not named skips, and the one whose protocol is named replays the file on virtual time and prints `same` or the first difference.
 * Test sources only; compiled into the tests of the modules that have such a class.
 */
object KeptReplay {
    /** The protocols the file at [path] says can play it: one name per `connection` line, in the header. */
    fun protocolsIn(path: File): List<String> =
        path.inputStream().buffered().use { input ->
            val head = String(input.readNBytes(HEADER_BYTES), Charsets.ISO_8859_1)
            head
                .lineSequence()
                .filter { it.startsWith("connection ") }
                .map { it.removePrefix("connection ").substringBefore(' ') }
                .toList()
        }

    /** Replays the file `core.replay.file` names with the protocol [protocol] makes, unless the file says another protocol made it. */
    fun play(protocol: (BufferFactory) -> Protocol) {
        val path = System.getProperty("core.replay.file").orEmpty()
        Assume.assumeTrue("no recording was given (-Pfile=<path>)", path.isNotEmpty())
        val memory = BufferFactory.managed()
        val player = protocol(memory)
        val names = protocolsIn(File(path))
        Assume.assumeTrue(
            "the recording is played by ${names.ifEmpty { listOf("(no protocol named)") }}, not ${player.name}",
            player.name in names,
        )
        replayTest(recordingFile(FilePath.of(path).getOrElse { error("$it") }), player, memory) { played ->
            println("REPLAY RESULT ${if (played.result == ReplayResult.Same) "same" else "DIFFERENT"} (${player.name}): $played")
            val marker = System.getProperty("core.replay.marker").orEmpty()
            if (marker.isNotEmpty()) File(marker).also { it.parentFile.mkdirs() }.writeText("played ${player.name}\n")
            played.assertSameAsRecorded()
        }
    }

    private const val HEADER_BYTES = 64 * 1024
}
