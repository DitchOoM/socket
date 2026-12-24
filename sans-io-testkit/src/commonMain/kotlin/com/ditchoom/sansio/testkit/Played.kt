package com.ditchoom.sansio.testkit

import com.ditchoom.sansio.Handed
import com.ditchoom.sansio.Lacks
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.PlayedCall
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.Recording
import com.ditchoom.sansio.Replayable
import com.ditchoom.sansio.Where
import kotlin.time.Duration

/**
 * How a replay went: did the new code do what the recording says the old code did? A different result is normal after a
 * fix, so it is a report and not a failure; a regression test that wants the same insists with [Played.assertSameAsRecorded].
 */
public sealed interface ReplayResult {
    /** Every answer the machines gave is the answer the recording holds, to its end (or to its cut). */
    public object Same : ReplayResult {
        override fun toString(): String = "Same"
    }

    /**
     * The new code did something else, first at input number [input] of the recording ([what], on [session], at [at] on the
     * recording's clock): [recorded] is what the old code answered, [played] what the new code did. [delivered] inputs of the
     * recording went on to be delivered after it, and [misfit] of those no longer fit what the new code was waiting for.
     */
    public class Different internal constructor(
        public val at: Nanos,
        public val input: Int,
        public val what: String,
        public val session: Where.Session,
        public val recorded: String,
        public val played: String,
        public val delivered: Int,
        public val misfit: Int,
        /** What the recording does not have of what its machines were given: a difference can come from that alone. */
        public val lacks: Lacks,
    ) : ReplayResult {
        override fun toString(): String =
            "left the recording at ${seconds(at)}, at input $input ($what, $session)\n" +
                "  recorded: $recorded\n" +
                "  played:   $played\n" +
                "  after that: ${plural(delivered, "input")} delivered, $misfit no longer fit" + without(lacks)
    }

    /**
     * The recording cannot go on at [at]: the new code asked something the recorded peer never answered, or the recording
     * lacks what its inputs need. The peer is a tape, not a server.
     */
    public class Stuck internal constructor(
        public val at: Nanos,
        public val why: String,
        /** What the recording does not have of what its machines were given. */
        public val lacks: Lacks,
    ) : ReplayResult {
        override fun toString(): String = "stuck at ${seconds(at)}: $why" + without(lacks)
    }
}

/**
 * A recording played on virtual time ([play], [replayTest]): the [result], what the repeated calls were answered
 * ([calls], the player's own types), and the buffers the replay took, held until [close].
 */
public class Played internal constructor(
    /** Whether the new code did what the recording says the old code did. */
    public val result: ReplayResult,
    /** How many inputs the recording holds. */
    public val inputs: Int,
    /** How many of them were delivered (the others no longer fit). */
    public val delivered: Int,
    /** The recorded time the replay covered, on its virtual clock: nothing waited for it. */
    public val covered: Duration,
    /** Whether the recording was handed whole; a cut one is followed only up to its cut. */
    public val handed: Handed,
    /** What the new code answered each repeated call, in the order they were repeated. */
    public val calls: List<PlayedCall>,
    private val replayed: Recorder<out Replayable>,
    private val recordedAs: Map<String, Where.Session>,
) {
    /** The session of the recording that [played], a session of this replay, played. */
    internal fun recordedSession(played: Where.Session): Where.Session = recordedAs[played.name] ?: played

    /** The [index]th repeated call. */
    public fun call(index: Int): PlayedCall = calls[index]

    /** What the new code did, recorded as the replay went: the answers a recording that follows itself holds. */
    internal fun replayedRecording(): Recording<out Replayable> = replayed.recording()

    /** Fails with the report when the new code did not follow the recording. */
    public fun assertSameAsRecorded() {
        if (result != ReplayResult.Same) throw AssertionError("did not follow the recording: $this")
    }

    /** Gives back every buffer the replay took (its own record of what it did). Once and for all; any number of times. */
    public fun close(): Unit = replayed.release()

    override fun toString(): String =
        when (result) {
            ReplayResult.Same ->
                "played ${seconds(Nanos(covered.inWholeNanoseconds))} of recorded time: followed the recording " +
                    (if (handed == Handed.Whole) "to its end" else "to its cut") + ", $delivered of $inputs inputs"
            else -> "$result"
        }
}

/** [Played] could not even begin: the file or the player is not what the replay needs. */
public sealed class ReplayRefused(
    message: String,
) : AssertionError(message) {
    /** The file could not be read: [failure] says why. */
    public class Unreadable internal constructor(
        public val failure: com.ditchoom.sansio.ReadFailure,
    ) : ReplayRefused("the recording could not be read: $failure")

    /** The file holds facts to read; only a recording of real bytes can be played. */
    public class NotPlayable internal constructor() : ReplayRefused("a file of facts is for reading and cannot be played")

    /** The recording was made by [recorded]; this player plays [wanted], and the bytes would be read as something else. */
    public class OtherMachine internal constructor(
        public val recorded: String,
        public val wanted: String,
    ) : ReplayRefused("the recording was made by '$recorded', this player plays '$wanted'")
}

internal fun without(lacks: Lacks): String = if (lacks == Lacks.None) "" else "\n  recorded without: $lacks"

internal fun seconds(at: Nanos): String {
    if (at.raw < 1_000_000) return "${at.raw} ns"
    val ms = at.raw / 1_000_000
    val frac = (ms % 1000).toString().padStart(3, '0')
    return "${ms / 1000}.$frac s"
}

internal fun plural(
    n: Int,
    word: String,
): String = if (n == 1) "$n $word" else "$n ${word}s"
