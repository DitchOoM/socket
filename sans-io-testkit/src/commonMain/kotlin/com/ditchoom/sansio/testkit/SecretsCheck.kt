@file:OptIn(RecordsRealBytes::class)

package com.ditchoom.sansio.testkit

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.sansio.RealBytesOnCi
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.RecordingEdit
import com.ditchoom.sansio.RecordsRealBytes
import com.ditchoom.sansio.Replayable
import com.ditchoom.sansio.ScrubContents
import com.ditchoom.sansio.Secrets
import com.ditchoom.sansio.edit
import com.ditchoom.sansio.encode

/** What a recording says of a secret, though its protocol was to hide it. */
public sealed interface SecretTrace {
    /** Secret number [index] of those given is in the recording: as it is, percent-encoded or in base64. */
    public class Found internal constructor(
        public val index: Int,
    ) : SecretTrace {
        override fun toString(): String = "secret number $index is in the recording"
    }

    /**
     * Two recordings that differ in nothing but the secrets are different files, first at byte [at]: something in them (a checksum, a
     * length, a choice the protocol made) depends on the secrets, so guesses can be tried on the file.
     */
    public class Depends internal constructor(
        public val at: Int,
    ) : SecretTrace {
        override fun toString(): String = "the file depends on the secrets, first at byte $at"
    }
}

/** A recording was to hold nothing of its secrets, and does: [traces]. */
public class SecretsRecorded internal constructor(
    public val traces: List<SecretTrace>,
) : AssertionError("a recording of real bytes shows its secrets: ${traces.joinToString("; ")}")

/**
 * The check a protocol with secrets runs on its recordings: [record] makes the same recording twice, once with each of [secrets] and
 * [others] (the same number of them, each as long as its partner), and neither may be found in it, in any form a scrub knows. The
 * two files must be the same byte for byte, which also shows a checksum that depends on a secret. [record]'s recorder is given back.
 *
 * ```
 * @Test fun aPasswordLeavesNoTrace() =
 *     assertNoSecretsRecorded("mqtt5-client/1", listOf("hunter22"), listOf("9f3kd0aa")) { secret -> recordedWith(secret[0]) }
 * ```
 *
 * @throws SecretsRecorded with everything that shows.
 */
public fun assertNoSecretsRecorded(
    protocol: String,
    secrets: List<String>,
    others: List<String>,
    record: (List<String>) -> Recorder<out Replayable>,
) {
    if (secrets.map { it.length } != others.map { it.length }) throw SecretsNotAlike()
    val memory = BufferFactory.managed()
    val traces = ArrayList<SecretTrace>()
    val files =
        listOf(secrets, others).map { given ->
            val recorder = record(given)
            try {
                for ((i, one) in given.withIndex()) {
                    val searched = recorder.recording().edit(memory, RecordingEdit.Scrub(Secrets.of(one), ScrubContents.Keep))
                    if (searched.scrub.unmatched.size == 0) traces += SecretTrace.Found(i)
                    searched.release()
                }
                recorder.recording().encode(memory, protocol, RealBytesOnCi.Allow)
            } finally {
                recorder.release()
            }
        }
    val (one, two) = files
    val differs = (0 until minOf(one.limit(), two.limit())).firstOrNull { one[it] != two[it] }
    // The checksum of the whole file stands before its end mark, so the first difference is the one in the facts.
    if (differs !=
        null
    ) {
        traces += SecretTrace.Depends(differs)
    } else if (one.limit() !=
        two.limit()
    ) {
        traces += SecretTrace.Depends(minOf(one.limit(), two.limit()))
    }
    for (file in files) file.freeNativeMemory()
    if (traces.isNotEmpty()) throw SecretsRecorded(traces)
}

/** [assertNoSecretsRecorded] was given secrets and others of different number or length. */
public class SecretsNotAlike : IllegalArgumentException()
