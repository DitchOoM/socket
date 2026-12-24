@file:OptIn(com.ditchoom.transport.InternalSocketApi::class)

package com.ditchoom.http.testkit

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.http.h1.Http1Protocol
import com.ditchoom.http.h2.Http2Protocol
import com.ditchoom.sansio.ReadBack
import com.ditchoom.sansio.RecordingFile
import com.ditchoom.sansio.testkit.ReplayResult
import com.ditchoom.sansio.testkit.play
import com.ditchoom.sansio.testkit.recordingOf
import com.ditchoom.tcp.TcpWire
import kotlinx.coroutines.test.runTest
import org.junit.Assume.assumeTrue
import java.io.File
import java.util.zip.GZIPInputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * Plays every sans-io recording of a folder: HTTP/1 and HTTP/2 by the protocol's own machine, whose answers are compared with the recorded
 * ones, and TCP by [TcpPeer] to an app that makes the recorded calls again ([TcpTrip]). For recordings of real devices, which stay
 * outside the repository:
 *
 * ```
 * TRIP_RECORDINGS=<folder> ./gradlew :http-testkit:jvmTest --tests '*TripRecordingsReplayTests' --rerun
 * ```
 *
 * It takes `rec*.gz` at any depth, each content once, and is skipped without a folder. A `TRIP` line says what came of each file, the
 * last ones count them. The test is red when a recording that lacks nothing plays otherwise; one of an older format says what it lacks,
 * and its difference is told only. A told difference can hold bytes of the recording: the output is as private as the folder. The QUIC
 * traces of a trip (HTTP/3 and WebTransport are in them) are played by `TripTracesReplayTests` of `:quic-quiche`.
 */
class TripRecordingsReplayTests {
    private sealed interface Course {
        data object Same : Course

        class Left(
            val how: String,
            val lacking: String,
        ) : Course

        class NotPlayable(
            val why: String,
        ) : Course
    }

    @Test
    fun everyRecordingOfTheFolderDoesTheSameAgain() {
        val folder = System.getenv("TRIP_RECORDINGS").orEmpty()
        assumeTrue("TRIP_RECORDINGS names no folder", folder.isNotEmpty())
        val seen = HashSet<Int>()
        val counts = sortedMapOf<String, Int>()
        val wrong = ArrayList<String>()
        for (file in File(folder).walkTopDown().filter { it.isFile && it.name.startsWith("rec") && it.name.endsWith(".gz") }.sorted()) {
            val bytes = GZIPInputStream(file.inputStream()).use { it.readBytes() }
            if (!seen.add(bytes.contentHashCode())) continue
            val format = bytes.decodeToString(0, minOf(bytes.size, 64)).split(' ').getOrElse(1) { "?" }
            val (kind, course) = courseOf(bytes)
            val said =
                when (course) {
                    Course.Same -> "same"
                    is Course.Left -> "differs"
                    is Course.NotPlayable -> "not playable"
                }
            counts.merge("$format $kind $said", 1, Int::plus)
            val told =
                when (course) {
                    Course.Same -> ""
                    is Course.Left -> ": ${course.how}"
                    is Course.NotPlayable -> ": ${course.why}"
                }
            println("TRIP ${file.name} $format $kind ${bytes.size} B $said$told")
            if (course is Course.Left && course.lacking == NOTHING) wrong += file.name
        }
        counts.forEach { (what, count) -> println("TRIP TOTAL $count $what") }
        assertTrue(seen.isNotEmpty(), "no recording in the folder")
        assertEquals(emptyList(), wrong, "recordings that lack nothing and play otherwise")
    }

    private fun courseOf(bytes: ByteArray): Pair<String, Course> {
        val memory = BufferFactory.managed()
        val read =
            when (val read = RecordingFile.read(memory.wrap(bytes), memory)) {
                is ReadBack.Replayable -> read
                is ReadBack.ForReading -> return "facts" to Course.NotPlayable("facts for reading")
                is ReadBack.Unreadable -> return "unreadable" to Course.NotPlayable("$read")
            }
        try {
            val protocols = (0 until read.connections.size).map { read.connections[it].protocol }.distinct()
            val kind = protocols.joinToString("+").ifEmpty { "no connection" }
            return kind to
                when {
                    protocols.isEmpty() -> Course.NotPlayable("it holds no connection")
                    protocols.all { it == TcpWire.PROTOCOL } -> tcp(bytes, read)
                    protocols.all { it in machines } -> machine(read)
                    else -> Course.NotPlayable("its connections are of a protocol this library has no machine of")
                }
        } finally {
            read.release()
        }
    }

    private fun machine(read: ReadBack.Replayable): Course {
        val played = play(read, { machines.getValue(it.protocol)() })
        try {
            return when (val result = played.result) {
                ReplayResult.Same -> Course.Same
                is ReplayResult.Different -> Course.Left("input ${result.input} of ${played.inputs}: $result", "${result.lacks}")
                is ReplayResult.Stuck -> Course.Left("$result", "${result.lacks}")
            }
        } finally {
            played.close()
        }
    }

    /** What a TCP recording lacks is nothing of TCP: its facts are the same in every format. */
    private fun tcp(
        bytes: ByteArray,
        read: ReadBack.Replayable,
    ): Course {
        val trip = TcpTrip(read)
        try {
            runTest(timeout = 1.minutes) { play(trip, recordingOf(BufferFactory.managed().wrap(bytes))) }
        } catch (e: AssertionError) {
            trip.differences += "the replay does not end: ${e.message}"
        }
        return if (trip.differences.isEmpty()) Course.Same else Course.Left(trip.differences.joinToString("; "), NOTHING)
    }

    private companion object {
        const val NOTHING = "nothing"

        val machines =
            mapOf(
                "http1-client/1" to { Http1Protocol(BufferFactory.managed()) },
                "http2-client/1" to { Http2Protocol(BufferFactory.managed()) },
            )
    }
}
