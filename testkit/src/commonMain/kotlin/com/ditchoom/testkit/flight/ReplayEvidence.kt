@file:OptIn(ExperimentalSansIoApi::class, RecordsRealBytes::class)

package com.ditchoom.testkit.flight

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.file.path.FilePath
import com.ditchoom.outcome.Value
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Protocol
import com.ditchoom.sansio.RealBytesOnCi
import com.ditchoom.sansio.RealBytesRefusedOnCi
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.RecordsRealBytes
import com.ditchoom.sansio.Replayable
import com.ditchoom.sansio.RunsWhere
import com.ditchoom.sansio.encode
import com.ditchoom.sansio.finish
import com.ditchoom.sansio.testkit.RecordingSource

/** The file [path] could not be read as a recording. */
class RecordingFileUnreadable(
    val path: FilePath,
) : IllegalStateException() {
    override fun toString(): String = "RecordingFileUnreadable($path)"
}

/**
 * The file at [path] as a recording to replay: `replayTest(recordingFile(path), player)`. Read when the test runs, in [memory].
 * Platforms without files (JS, wasm) refuse with [RecordingFileUnreadable].
 */
fun recordingFile(
    path: FilePath,
    memory: BufferFactory = BufferFactory.managed(),
): RecordingSource = RecordingSource { readBytesFile(path.text, memory) }

/**
 * Where a test on virtual time keeps what a replay needs, and what is saved of it when the test fails: pass it to
 * `recordedTest(replay) { ... }`, and give [recorder] to the transport the test runs on (`Replaying.of(recorder, clock, memory)`).
 * On failure the recording is written, with the other evidence, as `<method>.replay.recording`, and the failure names the file and
 * the one line that plays it. A passing test writes nothing. [recordedTest] gives the recorder back when the test ends.
 *
 * Real bytes are never written on a CI machine unless [onCi] says [RealBytesOnCi.Allow]: the failure says so instead.
 *
 * ```
 * @OptIn(RecordsRealBytes::class)
 * @Test fun ordersPageTwo() {
 *     val replay = ReplayEvidence(Recorder(8.MiB, WhenFull.Stop), Http1Protocol(memory), memory)
 *     recordedTest(replay) {
 *         val transport = VirtualTransport(clock, memory).also { it.replaying = Replaying.of(replay.recorder, clock, memory) }
 *         ...                                       // fails:  replay: build/core-flight/OrdersTest/ordersPageTwo.replay.recording
 *     }                                             //         play: replayTest(recordingFile(...), Http1Protocol(...))
 * }
 * ```
 */
@ExperimentalSansIoApi
@RecordsRealBytes
class ReplayEvidence(
    val recorder: Recorder<out Replayable>,
    private val protocol: Protocol,
    private val memory: BufferFactory,
    private val onCi: RealBytesOnCi = RealBytesOnCi.Refuse,
    private val where: RunsWhere = RunsWhere.Detected,
) {
    /** Writes the recording of a failed test [test] and says what happened to it. */
    internal fun save(test: TestName): ReplaySaved {
        val kept = recorder.recording()
        if (kept.all.isEmpty()) return ReplaySaved.NothingRecorded
        recorder.finish()
        val directory = flightDirectory() + "/" + test.testClass
        val path = "$directory/${test.method}.replay.recording"
        val file =
            try {
                recorder.recording().encode(memory, protocol.name, onCi, where)
            } catch (refused: RealBytesRefusedOnCi) {
                return ReplaySaved.RealBytesOnCi
            }
        try {
            if (!makeDirectories(directory) || !writeBytesFile(path, file)) return ReplaySaved.Unwritable(filePathOf(directory))
        } finally {
            file.freeNativeMemory()
        }
        val name = protocol::class.simpleName ?: "Protocol"
        return ReplaySaved.Saved(
            filePathOf(repoRelative(path)),
            "replayTest(recordingFile(FilePath.of(\"${repoRelative(
                path,
            )}\").getOrElse { error(\"\$it\") }), $name(/* as the test made it */))",
        )
    }

    internal fun release() = recorder.release()
}

/** What became of the replay recording of a failed test. */
sealed interface ReplaySaved {
    /** Written to [path]; [line] plays it. */
    @Value
    class Saved internal constructor(
        val path: FilePath,
        val line: String,
    ) : ReplaySaved

    /** Nothing was recorded: the test never ran on a transport that records. */
    data object NothingRecorded : ReplaySaved

    /** The recording holds real bytes and this is a CI machine: [RealBytesOnCi.Allow] says it may be written. */
    data object RealBytesOnCi : ReplaySaved

    /** [directory] could not be written to (or this platform has no files). */
    @Value
    class Unwritable internal constructor(
        val directory: FilePath,
    ) : ReplaySaved

    /** The lines a failure message says about it. */
    val note: String
        get() =
            when (this) {
                is Saved -> "replay recording: $path\nplay it with: $line"
                NothingRecorded -> "replay recording: none, the test recorded nothing"
                RealBytesOnCi -> "replay recording: not written, it holds real bytes and this is CI (RealBytesOnCi.Allow lets it)"
                is Unwritable -> "replay recording: could not be written under $directory"
            }
}

/** A test failure on virtual time: [saved] says what became of its replay recording, and [cause] is the failure itself. */
class ReplayRecorded internal constructor(
    failure: Throwable,
    val saved: ReplaySaved,
) : AssertionError(linesCut(failure.toString()) + "\n" + saved.note, failure)

/** Runs [body]; when it fails, saves [evidence] and throws [ReplayRecorded]. [site] names the test. */
internal suspend inline fun <T> aroundReplay(
    evidence: ReplayEvidence,
    site: Throwable,
    body: () -> T,
): T =
    try {
        body()
    } catch (failure: Throwable) {
        if (isTestAbort(failure) || failure is RecordedFailure || failure is ReplayRecorded) throw failure
        throw ReplayRecorded(failure, evidence.save(TestFlights.nameOf(site)))
    } finally {
        evidence.release()
    }
