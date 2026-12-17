package com.ditchoom.sansio.testkit

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.managed
import com.ditchoom.sansio.Protocol
import com.ditchoom.sansio.ReadBack
import com.ditchoom.sansio.RecordingFile
import kotlin.time.Duration

/**
 * Where a test gets the bytes of a recording file: a resource, a file it reads, a string in the test. The kit reads no file
 * itself, so it needs no platform's file API; a module that has one adds an overload that names a path.
 */
public fun interface RecordingSource {
    /** The file's bytes, from position to limit. */
    public fun bytes(): ReadBuffer
}

/**
 * A recording of a failure, as a test: reads the file, plays it on virtual time with [protocol], and hands the result to
 * [check]. Whatever [check] does not assert is reported by [Played.toString]; call [Played.assertSameAsRecorded] to insist that the
 * new code does what the recording says the old code did. Everything the replay took is given back when the test returns.
 *
 * ```
 * @Test fun ordersPageTwo() = replayTest(OrdersFile, Http1Protocol(memory)) { played ->
 *     assertEquals(Answer.Status(200), played.call(0).answer)
 * }
 * ```
 *
 * @throws ReplayRefused when the file cannot be read or played, or [protocol] is not the one that made it.
 */
public fun replayTest(
    file: RecordingSource,
    protocol: Protocol,
    memory: BufferFactory = BufferFactory.managed(),
    tail: Duration = Duration.ZERO,
    check: (Played) -> Unit = {},
) {
    val bytes = file.bytes()
    val position = bytes.position()
    try {
        when (val read = RecordingFile.read(bytes, memory)) {
            is ReadBack.Unreadable -> throw ReplayRefused.Unreadable(read.failure)
            is ReadBack.ForReading -> throw ReplayRefused.NotPlayable()
            is ReadBack.Replayable -> {
                try {
                    val played = play(read, protocol, memory, tail)
                    try {
                        check(played)
                    } finally {
                        played.close()
                    }
                } finally {
                    read.release()
                }
            }
        }
    } finally {
        bytes.position(position)
    }
}

/** The bytes [bytes] as a [RecordingSource]. */
public fun recordingOf(bytes: ReadBuffer): RecordingSource = RecordingSource { bytes }
