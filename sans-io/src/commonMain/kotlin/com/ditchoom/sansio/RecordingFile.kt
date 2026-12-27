@file:OptIn(InternalBufferApi::class)

package com.ditchoom.sansio

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.utf8Size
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

        /**
         * Bytes a pinned outside tool sent to our own test server on this machine, with nothing of a person in them: a conformance
         * fixture. It may be written on CI and replayed without naming [RealBytesOnCi.Allow], because it holds no user data. Only
         * [recordConformance] writes it, and every such file says where its bytes came from ([Provenance]).
         */
        public val Synthetic: RecordingLabel = RecordingLabel("SYNTHETIC test tools only, no user data")

        /** The label whose first-line text is [line]; a file whose first line names none is damaged. */
        internal fun named(line: String): RecordingLabel =
            when (line) {
                Facts.line -> Facts
                RealBytes.line -> RealBytes
                Scrubbed.line -> Scrubbed
                Synthetic.line -> Synthetic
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

/** A connection of a file names its protocol and its address in one short line: [what] says which part is wrong. */
@ExperimentalSansIoApi
public class ConnectionInvalid(
    public val what: String,
) : IllegalArgumentException() {
    override fun toString(): String = "ConnectionInvalid($what)"
}

/** A fact of the recording is of [session], and the connections given to the writer do not hold it. */
@ExperimentalSansIoApi
public class ConnectionMissing(
    public val session: Where.Session,
) : IllegalArgumentException() {
    override fun toString(): String = "ConnectionMissing(${session.name})"
}

/** Where a recorded connection went, as the file says it: a person reads it at the top of the file. */
@ExperimentalSansIoApi
public sealed interface Origin {
    /** The recording does not say where. */
    public object Unknown : Origin {
        override fun toString(): String = "Origin.Unknown"
    }

    /** The connection went to [address] (`host:port`, a path, whatever the protocol calls an address): one line, 1 to [MAX_ADDRESS] bytes. */
    public class At(
        public val address: String,
    ) : Origin {
        init {
            if (address.isEmpty() || address.utf8Size() > MAX_ADDRESS || address.any { it == '\n' || it == '\r' }) {
                throw ConnectionInvalid("address of ${address.length} characters")
            }
        }

        override fun equals(other: Any?): Boolean = other is At && other.address == address

        override fun hashCode(): Int = address.hashCode()

        override fun toString(): String = "Origin.At($address)"
    }

    public companion object {
        /** The longest address of a connection line, in UTF-8 bytes. */
        public const val MAX_ADDRESS: Int = 128
    }
}

/**
 * One session of a file: [protocol] is the name of the protocol that can play it ([Protocol.name]), [origin] where it went.
 * A file holds any number of these, and they need not speak the same protocol.
 */
@ExperimentalSansIoApi
public class RecordedConnection(
    public val session: Where.Session,
    public val protocol: String,
    public val origin: Origin,
) {
    init {
        if (protocol.isEmpty() || protocol.utf8Size() > MAX_PROTOCOL || protocol.any { it <= ' ' || it == '\u007f' }) {
            throw ConnectionInvalid("protocol of ${protocol.length} characters")
        }
        if (session.name.isEmpty()) throw ConnectionInvalid("an empty session name")
    }

    override fun toString(): String = "RecordedConnection(${session.name}, $protocol, $origin)"

    public companion object {
        /** The longest protocol name of a connection line, in UTF-8 bytes. */
        public const val MAX_PROTOCOL: Int = 64
    }
}

/** The connections of a file, in the order their sessions first appear in it. */
@ExperimentalSansIoApi
public class Connections private constructor(
    private val list: List<RecordedConnection>,
) {
    /** How many connections. */
    public val size: Int get() = list.size

    /** Connection [index], from zero. */
    public operator fun get(index: Int): RecordedConnection = list[index]

    /** The connection of [session]; [ConnectionMissing] when there is none. */
    public fun of(session: Where.Session): RecordedConnection =
        list.firstOrNull { it.session == session } ?: throw ConnectionMissing(session)

    /** The protocol names of the connections, each once, in order of appearance. */
    public fun protocols(): List<String> = list.map { it.protocol }.distinct()

    override fun toString(): String = "Connections(${list.joinToString { "${it.session.name}:${it.protocol}" }})"

    public companion object {
        /** No connections: a recording of no facts. */
        public val None: Connections = Connections(emptyList())

        /** [connections], each session once. @throws ConnectionInvalid for a session named twice. */
        public fun of(vararg connections: RecordedConnection): Connections = of(connections.toList())

        /** [connections], each session once. @throws ConnectionInvalid for a session named twice. */
        public fun of(connections: List<RecordedConnection>): Connections {
            val seen = HashSet<String>()
            for (c in connections) if (!seen.add(c.session.name)) throw ConnectionInvalid("session ${c.session.name} named twice")
            return Connections(connections.toList())
        }

        /** Every session of [recording] as a connection that speaks [protocol], where nobody says: [Origin.Unknown]. */
        public fun speaking(
            recording: Recording<out Replayable>,
            protocol: String,
        ): Connections {
            val seen = LinkedHashSet<String>()
            for (r in recording.all) {
                val f = r.fact
                if (f is ReplayFact) seen += f.at.name
            }
            return of(seen.map { RecordedConnection(Where.Session(it), protocol, Origin.Unknown) })
        }
    }
}

/** When a recording began, by the wall clock: tokens that expire and "today" follow it. */
@ExperimentalSansIoApi
public sealed interface Began {
    /** Nobody knew the time. */
    public object Unknown : Began {
        override fun toString(): String = "Began.Unknown"
    }

    /** The recording began at [epochMillis] (milliseconds since 1970-01-01T00:00Z, never negative). */
    public class At(
        public val epochMillis: Long,
    ) : Began {
        init {
            if (epochMillis < 0) throw ConnectionInvalid("a start before 1970")
        }

        override fun equals(other: Any?): Boolean = other is At && other.epochMillis == epochMillis

        override fun hashCode(): Int = epochMillis.hashCode()

        override fun toString(): String = "Began.At($epochMillis)"
    }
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
 * The `v11` recording file: written from a recording the app saves, read back into a recording a test replays.
 *
 * ```
 * @OptIn(RecordsRealBytes::class)
 * val file = recorder.recording().encode(BufferFactory.Default, Connections.speaking(recorder.recording(), protocol.name), Began.At(startedAtMillis))    // bytes the app puts where it chose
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
    /**
     * The format this build writes: v11, which is v10 with the [kind][com.ditchoom.outcome.Failure.kind] of each failure whose class a file cannot keep. A file older
     * than v11 kept what it said of dialing again, and gives a kind that says the same. A v10 file is v9 with the turns in which the lane had stopped reading ([ReadsStarved]). A file older than v10
     * is read as lacking that ([Lack.StarvedReads]): a replay of it gives the machine reads that are never stopped. A v9 file is v8 with the order in which a turn took its calls ([TakenPlaces]), the turn that first saw a
     * close ([CloseSeen]), when a caller began to leave ([Leaving]), and a line that says what the recording lacks ([Lacks]) and, of a cut one,
     * how much it lost ([Lost]). What other threads did to a machine is told in it as the lane saw it. A file older than v9 is read as
     * lacking all of [Lack]. A v8 file is v7 with the failure that ended a link where there was one ([LossCause.Failed][com.ditchoom.outcome.LossCause.Failed]),
     * with what a rejection says of another network, and with what the reconnect plan decided ([RedialDecided]).
     * A v7 file is v6 with what an end says of dialing again, where that is "not as it is". A v6 file is v5 with the facts of a session's offline passes, with how many calls each turn took
     * ([CallsTaken]), and with the number of its link in every fact about a link ([LinkFact]). It also reads [OLDEST] and later. A v5 file has one link at a time: each fact is
     * read as the link's that opened last. It counted credits over all links
     * of a session, not on each, so a [Released] after the second link opened can name another credit than the one released.
     */
    public const val VERSION: Int = 11

    /** The oldest format this build reads. */
    public const val OLDEST: Int = 5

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
     * A recording of real bytes, from its start: a test replays [recorder]. [connections] say which protocol each session
     * speaks and where it went, [began] when it began; [label] says whether it was scrubbed. Times in the recording count from its
     * first fact. Its copies are in the memory the reader was given: [release] gives them back, once and for all.
     */
    public class Replayable internal constructor(
        public val connections: Connections,
        public val began: Began,
        public val label: RecordingLabel,
        public val recorder: Recorder<FromStart>,
        /** Where a [RecordingLabel.Synthetic] file's bytes came from; none for every other label. */
        public val provenance: ToolSource = ToolSource.None,
    ) : ReadBack {
        /** Gives every copy back; the recording is empty after it. */
        public fun release(): Unit = recorder.release()

        override fun toString(): String = "ReadBack.Replayable($connections, $began, $label, $recorder)"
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

    /** The file is of format [found], and this build reads [RecordingFile.OLDEST] to [RecordingFile.VERSION]. */
    public class UnknownVersion internal constructor(
        public val found: String,
    ) : ReadFailure {
        override fun toString(): String = "UnknownVersion($found, reads v${RecordingFile.OLDEST} to v${RecordingFile.VERSION})"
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
 * [memory]; give the buffer back with `freeNativeMemory()` once it is saved. [connections] name the protocol that can play each
 * session ([Protocol.name]) and where it went; [began] is when the recording began. Refused on a CI machine unless [onCi] says
 * [RealBytesOnCi.Allow]; [where] says whether this is a CI machine (by default the environment says). Times in the file are the differences between facts: the clock the recorder read is not in it.
 *
 * A recording that was cut is written as cut. Nothing here writes a file by itself: this is the only place the real bytes
 * leave the recorder, and the compiler asks for the opt-in.
 *
 * @throws RealBytesRefusedOnCi on CI without [RealBytesOnCi.Allow].
 * @throws ConnectionMissing when a fact is of a session [connections] do not hold.
 */
@ExperimentalSansIoApi
@RecordsRealBytes
public fun Recording<out Replayable>.encode(
    memory: BufferFactory,
    connections: Connections,
    began: Began = Began.Unknown,
    onCi: RealBytesOnCi = RealBytesOnCi.Refuse,
    where: RunsWhere = RunsWhere.Detected,
): PlatformBuffer {
    if (onCi.refuses && where.isCi()) throw RealBytesRefusedOnCi()
    return RecordingWriter.real(this, memory, connections, began, RecordingLabel.RealBytes, ToolSource.None)
}

/**
 * The file of a recording whose every session speaks [protocol] ([Protocol.name]), with no address and no start time: the
 * short way for one protocol. [encode] with [Connections] says more.
 *
 * @throws RealBytesRefusedOnCi on CI without [RealBytesOnCi.Allow].
 * @throws ConnectionInvalid when [protocol] is not one short word.
 */
@ExperimentalSansIoApi
@RecordsRealBytes
public fun Recording<out Replayable>.encode(
    memory: BufferFactory,
    protocol: String,
    onCi: RealBytesOnCi = RealBytesOnCi.Refuse,
    where: RunsWhere = RunsWhere.Detected,
): PlatformBuffer = encode(memory, Connections.speaking(this, protocol), Began.Unknown, onCi, where)

/**
 * The facts of this recording as a file to read: one line each, as a log prints them, so no real bytes are in it. A file of
 * facts is for people; it cannot be replayed.
 */
@ExperimentalSansIoApi
public fun Recording<*>.encodeFacts(memory: BufferFactory): PlatformBuffer = RecordingWriter.facts(this, memory)

/**
 * The file of a recording read back or made by [shrinkRecording][ReadBack.Replayable] and `scrubbed`: written with the connections, the start and the
 * label it has ([RecordingLabel.RealBytes], [RecordingLabel.Scrubbed] or [RecordingLabel.Synthetic]). A scrubbed or synthetic file may be written on a CI machine; a file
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
    where: RunsWhere = RunsWhere.Detected,
): PlatformBuffer {
    if (label == RecordingLabel.RealBytes && onCi.refuses && where.isCi()) throw RealBytesRefusedOnCi()
    return RecordingWriter.real(recorder.recording(), memory, connections, began, label, provenance)
}
