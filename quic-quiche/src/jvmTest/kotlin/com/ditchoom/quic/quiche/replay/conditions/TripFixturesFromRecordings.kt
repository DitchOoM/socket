package com.ditchoom.quic.quiche.replay.conditions

import com.ditchoom.trace.TraceEvent
import org.junit.Assume.assumeTrue
import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/**
 * Writes the conditions fixtures of the trips from a folder of recordings that stays outside the repository, as the
 * `conditionsFromTrace` command does for one (whose replay needs the simulation library, so it cannot run on its classpath):
 *
 * ```
 * TRIP_SLICES=<folder> TRIP_FIXTURES_OUT=<folder> ./gradlew :quic-quiche:jvmSimTest --tests '*TripFixturesFromRecordings' --rerun
 * ```
 *
 * `TRIP_SLICES` holds `windows.txt`, a line `<Name> <from-ms> <to-ms> <trace file name> <source text>` for each trip, and the trace files it
 * names. Skipped without the folders. What is written is [ConditionsCodegen]'s: windows, OS events, ordinals and documentation addresses.
 */
class TripFixturesFromRecordings {
    @Test
    fun everyTripOfTheFolderBecomesAFixture() {
        val slices = System.getenv("TRIP_SLICES").orEmpty()
        val out = System.getenv("TRIP_FIXTURES_OUT").orEmpty()
        assumeTrue("TRIP_SLICES and TRIP_FIXTURES_OUT name no folders", slices.isNotEmpty() && out.isNotEmpty())
        val folder = File(slices)
        val written = ArrayList<String>()
        for (line in File(folder, "windows.txt").readLines().filter { it.isNotBlank() }) {
            val (name, from, to, file, source) = line.split(' ', limit = 5)
            val events = TraceEvent.parseAll(File(folder, file).readLines())
            val converted =
                RecordingToConditions.convert(
                    name,
                    source,
                    events,
                    window = Window.Between(from.toLong().milliseconds, to.toLong().milliseconds),
                )
            when (converted) {
                is Converted.Refused -> println("TRIPFIXTURE $name refused: ${converted.why}")
                is Converted.Script -> {
                    val valName = name.replaceFirstChar { it.lowercase() }
                    File(out).mkdirs()
                    File(out, "$name.kt").writeText(ConditionsCodegen.fixture(converted.conditions, valName))
                    val c = converted.conditions
                    println(
                        "TRIPFIXTURE $name: ${c.link.size} link windows, ${c.os.size} os events, socketFull ${c.socketFull.size}, " +
                            "runFor ${c.runFor}, unclocked ${converted.unclocked}",
                    )
                    written += name
                }
            }
        }
        assertTrue(written.isNotEmpty(), "no trip became a fixture")
    }
}
