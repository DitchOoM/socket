package com.ditchoom.sansio.testkit

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.managed
import com.ditchoom.sansio.Player
import com.ditchoom.sansio.ReadBack
import com.ditchoom.sansio.RecordingEdit
import com.ditchoom.sansio.RecordingLabel
import com.ditchoom.sansio.ScrubContents
import com.ditchoom.sansio.Secrets
import com.ditchoom.sansio.edit
import com.ditchoom.sansio.toReadBack
import kotlin.time.Duration

/** What [scrubbed] answered. */
public sealed interface Scrubbed<out F : Any> {
    /**
     * The recording with its secrets overwritten, played again and failing the same way ([why]). Its label is
     * [RecordingLabel.Scrubbed]: it follows itself when played. [overwritten] bytes were changed (zero means nothing matched).
     * It holds copies: [ReadBack.Replayable.release] gives them back. A person should still look before it is shared.
     */
    public class Done<out F : Any> internal constructor(
        public val recording: ReadBack.Replayable,
        public val why: F,
        public val overwritten: ByteCount,
    ) : Scrubbed<F> {
        override fun toString(): String = "Scrubbed.Done(${overwritten.inWholeBytes} B overwritten)"
    }

    /** Overwriting changed what the check sees: it failed as [was], and now [now]. Nothing is kept. */
    public class Changed<out F : Any> internal constructor(
        public val was: F,
        public val now: Verdict<F>,
    ) : Scrubbed<F> {
        override fun toString(): String = "Scrubbed.Changed(was=$was, now=$now)"
    }

    /** The check passes on the recording as it is: there is no failure to keep. */
    public class NotFailing internal constructor() : Scrubbed<Nothing> {
        override fun toString(): String = "Scrubbed.NotFailing"
    }
}

/**
 * [recording] with known [secrets] (and, if [contents] says so, the contents of calls) overwritten by `x` of the same length,
 * played again, and answered only when [check] still fails the same way ([Verdict.Fails] values equal); otherwise
 * [Scrubbed.Changed] says what the check saw instead. Bytes the peer sent are searched as one stream per connection, so a
 * secret cut between two arrivals is found; the parts of a call are searched as one. A secret the protocol changes before it
 * is written (HTTP/2 header compression) is not found in the peer's bytes. Failure values held in the recording
 * (an error's text) are not scrubbed.
 *
 * ```
 * when (val s = scrubbed(read, { HttpReplay(memory) }, Secrets.of("Bearer 3f9c2a", "sid=88f1"), check = ::sameFailure)) {
 *     is Scrubbed.Done -> save(s.recording.encode(memory))
 *     is Scrubbed.Changed -> error("the secrets matter to the failure: ${s.was} became ${s.now}")
 *     is Scrubbed.NotFailing -> error("nothing to keep")
 * }
 * ```
 */
public fun <F : Any> scrubbed(
    recording: ReadBack.Replayable,
    player: () -> Player,
    secrets: Secrets,
    contents: ScrubContents = ScrubContents.Keep,
    memory: BufferFactory = BufferFactory.managed(),
    tail: Duration = Duration.ZERO,
    check: (Played) -> Verdict<F>,
): Scrubbed<F> {
    val trials = Trials(player, memory, tail, check)
    val whole = recording.recorder.recording()
    val first = trials.verdict(whole)
    if (first !is Verdict.Fails) return Scrubbed.NotFailing()
    val edited = whole.edit(memory, RecordingEdit.Scrub(secrets, contents))
    try {
        val after = trials.verdict(edited.recording)
        if (after != first) return Scrubbed.Changed(first.why, after)
        val played = play(edited.recording, player(), memory, tail)
        try {
            val rebased = edited.recording.edit(memory, RecordingEdit.AnsweredBy(played.replayedRecording(), played::recordedSession))
            try {
                val out = rebased.recording.toReadBack(memory, recording.machine, RecordingLabel.Scrubbed)
                return Scrubbed.Done(out, first.why, edited.overwritten)
            } finally {
                rebased.release()
            }
        } finally {
            played.close()
        }
    } finally {
        edited.release()
    }
}
