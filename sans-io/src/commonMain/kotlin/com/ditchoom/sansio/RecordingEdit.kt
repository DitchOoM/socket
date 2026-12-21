@file:OptIn(InternalBufferApi::class)

package com.ditchoom.sansio

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.bytes
import kotlin.time.Duration

/**
 * One change to a recording of real bytes, applied by [edit]: what [shrinkRecording][RecordingEdit] and a scrub are made of. Every
 * index counts the recording's replay facts (the facts of [Recording.all] that are [ReplayFact]s), from zero, in order.
 *
 * ```
 * val shorter = recording.edit(memory, RecordingEdit.KeepFirst(40))      // a view: nothing is copied
 * ... play shorter.recording ...
 * shorter.release()
 * ```
 */
@ExperimentalSansIoApi
public sealed interface RecordingEdit {
    /** Only the first [facts] facts, and the recording says it was cut there ([CutWhy.CutDown]). A view: nothing is copied. */
    public class KeepFirst(
        public val facts: Int,
    ) : RecordingEdit

    /** Everything but the facts of [session]. A view: nothing is copied. */
    public class DropSession(
        public val session: Where.Session,
    ) : RecordingEdit

    /** The call at place [seq] of [session] (its place, its call and its abandon) is gone, and the later places move up one. */
    public class DropCall(
        public val session: Where.Session,
        public val seq: Long,
    ) : RecordingEdit

    /** The quiet before fact [before] (the time since the fact before it) lasts [to] instead, and everything after it comes sooner. */
    public class ShortenGap(
        public val before: Int,
        public val to: Duration,
    ) : RecordingEdit

    /** The arrival at index [first] and the next arrival of its session (nothing else of that session between) are one arrival. */
    public class JoinArrivals(
        public val first: Int,
    ) : RecordingEdit

    /** The arrival at index [index] and the answer the machine gave it (the [Wanted] that follows): the bytes never came. A view. */
    public class DropArrival(
        public val index: Int,
    ) : RecordingEdit

    /** The turn of output that starts at index [index] ([FlushBegan]): its room, its linked bodies and its end are gone. A view. */
    public class DropTurn(
        public val index: Int,
    ) : RecordingEdit

    /** Known [secrets] (and, if [contents] says so, the contents of calls) overwritten with `x`s of the same length. */
    public class Scrub(
        public val secrets: Secrets,
        public val contents: ScrubContents,
    ) : RecordingEdit

    /**
     * What [replayed] holds instead of the answers of this recording, and the calls of this recording where [replayed] has
     * none: a recording whose answers are the ones the new code gave, so it follows itself when played. [replayed] is what
     * playing this recording recorded, and [AnsweredBy.named] says which recorded session each of its sessions played.
     */
    public class AnsweredBy(
        public val replayed: Recording<out Replayable>,
        /** The session of this recording that a session of [replayed] played (a replay makes new sessions, with names of their own). */
        public val named: (Where.Session) -> Where.Session,
    ) : RecordingEdit
}

/**
 * Which contents a scrub overwrites besides the known secrets: [Keep] none, or [Overwrite] the parts of every call that
 * [Protocol.contentParts] names. What the peer sent is never "contents": name its secrets as [Secrets].
 */
@ExperimentalSansIoApi
public sealed interface ScrubContents {
    /** No contents are overwritten; only known secrets are. */
    public object Keep : ScrubContents {
        override fun toString(): String = "ScrubContents.Keep"
    }

    /** The byte parts of each call that [protocol] says are its contents. */
    public class Overwrite(
        public val protocol: Protocol,
    ) : ScrubContents {
        override fun toString(): String = "ScrubContents.Overwrite(${protocol.name})"
    }
}

/**
 * Secrets known to the person who scrubs, as the text they appear as in the bytes (UTF-8): an authorization header's value, a
 * cookie, a token in a path. A scrub looks for each in every [SecretForm]: as it is, percent-encoded (`%20`, in upper and in
 * lower case), and base64 (the standard alphabet) at each of the three places it can start in a base64 text. It prints only how
 * many there are.
 *
 * What it does NOT find: a secret that went through a hash, a compression or an encryption before it was written (HTTP/2 header
 * compression, a TLS record, a gzip body); the URL-safe base64 alphabet; `+` for a space; a secret split by the protocol itself
 * (a header folded onto two lines). A recording of such bytes is not called scrubbed: see `scrubbed` in `sans-io-testkit`.
 *
 * ```
 * Secrets.of("Bearer 3f9c2a", "session=88f1", "reset=Zk3P")
 * ```
 */
@ExperimentalSansIoApi
public class Secrets private constructor(
    internal val texts: List<String>,
) {
    /** How many secrets. */
    public val size: Int get() = texts.size

    override fun toString(): String = "Secrets($size)"

    public companion object {
        /** The longest secret: 1 KiB. */
        public const val MAX_LENGTH: Int = 1024

        /** No secrets. */
        public val None: Secrets = Secrets(emptyList())

        /** [texts], each 1 to [MAX_LENGTH] characters. @throws SecretInvalid otherwise. */
        public fun of(vararg texts: String): Secrets {
            for (t in texts) if (t.isEmpty() || t.length > MAX_LENGTH) throw SecretInvalid(t.length)
            return Secrets(texts.toList())
        }

        internal fun ofTexts(texts: List<String>): Secrets = if (texts.isEmpty()) None else Secrets(texts)
    }
}

/** A way a secret can be written in bytes, all of which a scrub looks for. */
@ExperimentalSansIoApi
public sealed interface SecretForm {
    /** The secret's own UTF-8 bytes. */
    public object Plain : SecretForm {
        override fun toString(): String = "Plain"
    }

    /** Each byte but a letter, a digit or `-._~` as `%` and two hex digits, in upper and in lower case. */
    public object PercentEncoded : SecretForm {
        override fun toString(): String = "PercentEncoded"
    }

    /** Base64 (standard alphabet) as it is written after 0, 1 or 2 bytes of a longer text: the characters that do not depend on the neighbours. */
    public object Base64 : SecretForm {
        override fun toString(): String = "Base64"
    }

    public companion object {
        /** Every form a scrub looks for, in this order. */
        public val All: List<SecretForm> = listOf(Plain, PercentEncoded, Base64)
    }
}

/**
 * What a scrub looked at: the [searched] forms (none when there were no secrets), the [unmatched] secrets (found in no form
 * anywhere in the recording), and when each failure whose text held a secret was recorded ([failureTexts]): those failures are
 * kept as a stand-in of their branch with the text overwritten, because a protocol's own failure class cannot be rebuilt. A secret
 * found in the bytes the machine wrote ([SentBytes.Keep]) is not overwritten, and the sessions that wrote it are [sentSecret]: the file
 * would no longer say what the machine writes.
 */
@ExperimentalSansIoApi
public class ScrubFindings internal constructor(
    public val searched: List<SecretForm>,
    public val unmatched: Secrets,
    public val failureTexts: List<Nanos>,
    public val sentSecret: List<Where.Session>,
) {
    override fun toString(): String =
        "ScrubFindings(searched=$searched, unmatched=$unmatched, failureTexts=${failureTexts.size}, sentSecret=${sentSecret.size})"

    internal companion object {
        val None = ScrubFindings(emptyList(), Secrets.None, emptyList(), emptyList())
    }
}

/** A secret of [length] characters is empty or longer than [Secrets.MAX_LENGTH]. */
@ExperimentalSansIoApi
public class SecretInvalid(
    public val length: Int,
) : IllegalArgumentException() {
    override fun toString(): String = "SecretInvalid($length characters)"
}

/** What a recording holds, in numbers: its [facts], how many of them are [inputs], its [sessions], and the [held] bytes of copies. */
@ExperimentalSansIoApi
public class Shape(
    public val facts: Int,
    public val inputs: Int,
    public val sessions: Int,
    public val held: ByteCount,
) {
    override fun equals(other: Any?): Boolean =
        other is Shape && other.facts == facts && other.inputs == inputs && other.sessions == sessions && other.held == held

    override fun hashCode(): Int = ((facts * 31 + inputs) * 31 + sessions) * 31 + held.inWholeBytes.hashCode()

    override fun toString(): String = "Shape($facts facts, $inputs inputs, $sessions sessions, ${held.inWholeBytes} B)"
}

/** The shape of this recording's replay facts. */
@ExperimentalSansIoApi
public fun Recording<out Replayable>.shape(): Shape {
    var facts = 0
    var inputs = 0
    var held = 0L
    val sessions = HashSet<String>()
    for (r in all) {
        val f = r.fact
        if (f !is ReplayFact) continue
        facts++
        if (f is ReplayInput) inputs++
        if (f is HoldsBytes) held += f.held.inWholeBytes
        sessions.add(f.at.name)
    }
    return Shape(facts, inputs, sessions.size, held.bytes)
}

/**
 * A recording that an edit made: [recording] is to play, and [release] gives back every copy the edit made. An edit that
 * only leaves facts out ([RecordingEdit.KeepFirst], [RecordingEdit.DropSession]) shares the facts of the recording it came from,
 * which must not be released before this is.
 */
@ExperimentalSansIoApi
public class Edited internal constructor(
    /** The edited recording. */
    public val recording: Recording<out Replayable>,
    private val owner: Owner,
    /** How many bytes a scrub overwrote; zero for the other edits. */
    public val overwritten: ByteCount,
    /** What a scrub looked at; nothing for the other edits. */
    public val scrub: ScrubFindings = ScrubFindings.None,
) {
    /** Gives back what the edit copied. Once and for all; any number of times. */
    public fun release() {
        when (val o = owner) {
            Owner.Shared -> Unit
            is Owner.Owns -> o.recorder.release()
        }
    }

    override fun toString(): String = "Edited($recording)"
}

/** Whether an edit made copies of its own to give back. */
internal sealed interface Owner {
    /** The facts are the source's: nothing to give back. */
    object Shared : Owner

    /** The facts are copies kept by [recorder]. */
    class Owns(
        val recorder: Recorder<FromStart>,
    ) : Owner
}

/**
 * This recording changed by [edit], the copies it makes in [memory].
 *
 * @throws RecordingMiscounted when an edit's own count of facts is wrong (a bug of the library).
 */
@ExperimentalSansIoApi
public fun Recording<out Replayable>.edit(
    memory: BufferFactory,
    edit: RecordingEdit,
): Edited = Editing(this, memory).apply(edit)

/**
 * A copy of this recording as what a file read gives ([ReadBack.Replayable]): its copies are made in [memory], and
 * [ReadBack.Replayable.release] gives them back. [connections] and [began] are what a file of it says.
 */
@ExperimentalSansIoApi
public fun Recording<out Replayable>.toReadBack(
    memory: BufferFactory,
    connections: Connections,
    began: Began,
    label: RecordingLabel,
): ReadBack.Replayable {
    // The synthetic label is [recordConformance]'s alone: a recording made here would claim "no user data" with nobody having checked.
    if (label == RecordingLabel.Synthetic) throw SyntheticRefused("only recordConformance writes the synthetic label")
    return ReadBack.Replayable(connections, began, label, Editing(this, memory).copyAll())
}
