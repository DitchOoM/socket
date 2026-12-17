@file:OptIn(InternalBufferApi::class)

package com.ditchoom.sansio

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import kotlin.jvm.JvmInline

/**
 * What the first line of a recording file says it holds. The label is the first thing a person or a repository check
 * sees, so it never depends on reading the rest.
 */
@ExperimentalSansIoApi
@JvmInline
public value class RecordingLabel internal constructor(
    internal val line: String,
) {
    override fun toString(): String = line

    public companion object {
        /** The facts of layers, as text: for reading, never for replay. Same rules as a log. */
        public val Facts: RecordingLabel = RecordingLabel("FACTS")

        /** Real bytes: real passwords and messages. Never share it; a place you chose keeps it. */
        public val RealBytes: RecordingLabel = RecordingLabel("REAL-BYTES do not share")

        /**
         * Real bytes in which the secrets a person named were searched for, in their plain, percent-encoded and base64 forms, and
         * overwritten wherever the test kit could read them. It does NOT say the file holds no secret: one that went through a hash
         * (a checksum of the bytes we sent is kept), a compression or an encryption is not found, nor one nobody named. A recording
         * where a protocol names such a layer is never given this label. A person should still look before it is shared.
         */
        public val Scrubbed: RecordingLabel = RecordingLabel("SCRUBBED check before sharing")

        /** The label whose first-line text is [line]; a file whose first line names none is damaged. */
        internal fun named(line: String): RecordingLabel =
            when (line) {
                Facts.line -> Facts
                RealBytes.line -> RealBytes
                Scrubbed.line -> Scrubbed
                else -> throw Damage("the first line names no label")
            }
    }
}

/**
 * Whether a recording of real bytes may be written on a continuous-integration machine (the environment says `CI`). The
 * default refuses: a real recording on a shared runner ends up in logs and artifacts. Say [Allow] by name where that is meant.
 */
@ExperimentalSansIoApi
@JvmInline
public value class RealBytesOnCi private constructor(
    private val allowed: Int,
) {
    internal val refuses: Boolean get() = allowed == 0

    override fun toString(): String = if (allowed == 0) "RealBytesOnCi.Refuse" else "RealBytesOnCi.Allow"

    public companion object {
        public val Refuse: RealBytesOnCi = RealBytesOnCi(0)
        public val Allow: RealBytesOnCi = RealBytesOnCi(1)
    }
}

/** A recording of real bytes was asked to be written on a CI machine, and [RealBytesOnCi.Allow] was not said. */
@ExperimentalSansIoApi
public class RealBytesRefusedOnCi : IllegalStateException() {
    override fun toString(): String =
        "RealBytesRefusedOnCi: a recording of real bytes is not written on CI unless RealBytesOnCi.Allow is said"
}

/** The machine name of a file is one line of 1 to [RecordingFile.MAX_LINE] characters. */
@ExperimentalSansIoApi
public class MachineNameInvalid(
    public val name: String,
) : IllegalArgumentException() {
    override fun toString(): String = "MachineNameInvalid(${name.length} characters)"
}

/** [ReadLimits] was given [maxFacts] or [maxLines] outside 1 to 16 777 216. */
@ExperimentalSansIoApi
public class ReadLimitsOutOfRange(
    public val maxFacts: Int,
    public val maxLines: Int,
) : IllegalArgumentException() {
    override fun toString(): String = "ReadLimitsOutOfRange(maxFacts=$maxFacts, maxLines=$maxLines)"
}

/** A recording of [bytes] bytes does not fit one buffer. */
@ExperimentalSansIoApi
public class RecordingTooLarge(
    public val bytes: Long,
) : IllegalStateException() {
    override fun toString(): String = "RecordingTooLarge($bytes bytes)"
}

/** The writer counted [expected] bytes for a piece and wrote [wrote]: a bug of the writer. */
@ExperimentalSansIoApi
public class RecordingMiscounted(
    public val wrote: Int,
    public val expected: Int,
) : IllegalStateException() {
    override fun toString(): String = "RecordingMiscounted(wrote=$wrote, expected=$expected)"
}

/**
 * The `v3` recording file: written from a recording the app saves, read back into a recording a test replays.
 *
 * ```
 * @OptIn(RecordsRealBytes::class)
 * val file = recorder.recording().encode(BufferFactory.Default, machine = protocol.name)    // bytes the app puts where it chose
 * ...
 * when (val read = RecordingFile.read(file, BufferFactory.Default)) {
 *     is ReadBack.Replayable -> play(read.recorder)
 *     is ReadBack.ForReading -> read.lines.forEach(::println)
 *     is ReadBack.Unreadable -> error("${read.failure}")
 * }
 * ```
 *
 * The file never trusts itself: every size in it is checked against what the reader holds before anything is allocated for
 * it, and a file whose end or checksum is wrong is [ReadFailure.CutShort] or [ReadFailure.Damaged], never a shorter recording.
 */
@ExperimentalSansIoApi
public object RecordingFile {
    /** The format this build writes and reads. */
    public const val VERSION: Int = 3

    /** The longest line of the text header. */
    public const val MAX_LINE: Int = 256

    internal const val PREFIX: String = "socket-recording v"

    /**
     * Reads a file, [bytes] from its position to its limit (not moved). A file of real bytes comes back as a recording whose copies
     * are made by [memory]: [ReadBack.Replayable.release] gives them back. Never throws for what the file holds: what is wrong
     * with it is [ReadBack.Unreadable].
     */
    public fun read(
        bytes: ReadBuffer,
        memory: BufferFactory,
        limits: ReadLimits = ReadLimits.Default,
    ): ReadBack = RecordingReader(bytes, memory, limits).read()
}

/** What a reader will accept before it refuses a file: the file's own sizes never make it allocate more. */
@ExperimentalSansIoApi
public class ReadLimits(
    /** The most facts of one recording. */
    public val maxFacts: Int,
    /** The most lines of a facts file. */
    public val maxLines: Int,
) {
    init {
        if (maxFacts !in 1..MAX_FACTS || maxLines !in 1..MAX_FACTS) throw ReadLimitsOutOfRange(maxFacts, maxLines)
    }

    public companion object {
        private const val MAX_FACTS = 1 shl 24

        /** A million facts (a 16 MiB recording holds about a quarter of that) and the same lines. */
        public val Default: ReadLimits = ReadLimits(1_000_000, 1_000_000)
    }
}

/** What a read answered. */
@ExperimentalSansIoApi
public sealed interface ReadBack {
    /**
     * A recording of real bytes, from its start: a test replays [recorder]. [machine] is what made it; [label] says whether it
     * was scrubbed. Its copies are in the memory the reader was given: [release] gives them back, once and for all.
     */
    public class Replayable internal constructor(
        public val machine: String,
        public val label: RecordingLabel,
        public val recorder: Recorder<FromStart>,
    ) : ReadBack {
        /** Gives every copy back; the recording is empty after it. */
        public fun release(): Unit = recorder.release()

        override fun toString(): String = "ReadBack.Replayable($machine, $label, $recorder)"
    }

    /** Facts as text, to read: they cannot be played. */
    public class ForReading internal constructor(
        public val lines: List<String>,
    ) : ReadBack {
        override fun toString(): String = "ReadBack.ForReading(${lines.size} lines)"
    }

    /** The file could not be read, [failure] says why: [at] is where in the file (a byte, or a line of a facts file). */
    public class Unreadable internal constructor(
        public val at: Long,
        public val failure: ReadFailure,
    ) : ReadBack {
        override fun toString(): String = "ReadBack.Unreadable(at=$at, $failure)"
    }
}

/** Why a file could not be read. */
@ExperimentalSansIoApi
public sealed interface ReadFailure {
    /** The first line is not a recording's. */
    public object NotARecording : ReadFailure {
        override fun toString(): String = "NotARecording"
    }

    /** The file is of format [found], and this build reads only [RecordingFile.VERSION]. */
    public class UnknownVersion internal constructor(
        public val found: String,
    ) : ReadFailure {
        override fun toString(): String = "UnknownVersion($found, reads v${RecordingFile.VERSION})"
    }

    /** The file ends before its end mark: it was cut, and is never read as whole. */
    public object CutShort : ReadFailure {
        override fun toString(): String = "CutShort"
    }

    /** The file is whole but wrong: [why]. */
    public class Damaged internal constructor(
        public val why: String,
    ) : ReadFailure {
        override fun toString(): String = "Damaged($why)"
    }

    /** The file holds more than [ReadLimits] allows ([what]). */
    public class TooLarge internal constructor(
        public val what: String,
    ) : ReadFailure {
        override fun toString(): String = "TooLarge($what)"
    }
}

/**
 * The file of a recording of real bytes, to save where the app chose (a private file, a database, a bug report), made in
 * [memory]; give the buffer back with `freeNativeMemory()` once it is saved. [machine] is the protocol that can play it
 * ([Protocol.name]). Refused on a CI machine unless [onCi] says [RealBytesOnCi.Allow].
 *
 * A recording that was cut is written as cut. Nothing here writes a file by itself: this is the only place the real bytes
 * leave the recorder, and the compiler asks for the opt-in.
 *
 * @throws RealBytesRefusedOnCi on CI without [RealBytesOnCi.Allow].
 * @throws MachineNameInvalid when [machine] is not one short line.
 */
@ExperimentalSansIoApi
@RecordsRealBytes
public fun Recording<out Replayable>.encode(
    memory: BufferFactory,
    machine: String,
    onCi: RealBytesOnCi = RealBytesOnCi.Refuse,
): PlatformBuffer {
    if (onCi.refuses && runsOnCi()) throw RealBytesRefusedOnCi()
    return RecordingWriter.real(this, memory, machine, RecordingLabel.RealBytes)
}

/**
 * The facts of this recording as a file to read: one line each, as a log prints them, so no real bytes are in it. A file of
 * facts is for people; it cannot be replayed.
 */
@ExperimentalSansIoApi
public fun Recording<*>.encodeFacts(memory: BufferFactory): PlatformBuffer = RecordingWriter.facts(this, memory)

/**
 * The file of a recording read back or made by [shrinkRecording][ReadBack.Replayable] and `scrubbed`: written with the machine and the
 * label it has ([RecordingLabel.RealBytes] or [RecordingLabel.Scrubbed]). A scrubbed file may be written on a CI machine; a file
 * of real bytes is refused there unless [onCi] says [RealBytesOnCi.Allow]. Give the buffer back with `freeNativeMemory()`.
 *
 * ```
 * @OptIn(RecordsRealBytes::class)
 * val file = scrubbedRecording.encode(BufferFactory.Default)
 * ```
 *
 * @throws RealBytesRefusedOnCi on CI for a file of real bytes without [RealBytesOnCi.Allow].
 */
@ExperimentalSansIoApi
@RecordsRealBytes
public fun ReadBack.Replayable.encode(
    memory: BufferFactory,
    onCi: RealBytesOnCi = RealBytesOnCi.Refuse,
): PlatformBuffer {
    if (label == RecordingLabel.RealBytes && onCi.refuses && runsOnCi()) throw RealBytesRefusedOnCi()
    return RecordingWriter.real(recorder.recording(), memory, machine, label)
}
