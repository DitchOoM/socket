package com.ditchoom.sansio.testkit

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.managed
import com.ditchoom.sansio.Arrived
import com.ditchoom.sansio.BytesEncoding
import com.ditchoom.sansio.BytesSent
import com.ditchoom.sansio.FlushEnded
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Protocol
import com.ditchoom.sansio.ReadBack
import com.ditchoom.sansio.Recording
import com.ditchoom.sansio.RecordingEdit
import com.ditchoom.sansio.RecordingLabel
import com.ditchoom.sansio.Replayable
import com.ditchoom.sansio.ScrubContents
import com.ditchoom.sansio.ScrubFindings
import com.ditchoom.sansio.SecretForm
import com.ditchoom.sansio.Secrets
import com.ditchoom.sansio.Where
import com.ditchoom.sansio.edit
import com.ditchoom.sansio.toReadBack
import kotlin.time.Duration

/** What [scrubbed] answered. */
public sealed interface Scrubbed<out F : Any> {
    /**
     * The recording with its known secrets overwritten, played again and failing the same way ([why]). Its label is
     * [RecordingLabel.Scrubbed]: it follows itself when played. [overwritten] bytes were changed (zero means nothing matched).
     * [searched] says which forms of each secret were looked for (see [SecretForm]; none when there were no secrets).
     * It holds copies: [ReadBack.Replayable.release] gives them back.
     *
     * "Scrubbed" means only this: every place the test kit could read was searched for the secrets you named, in those forms. It
     * does not mean the file holds no secret. A secret you did not name, one that went through a hash (a checksum of what was
     * sent is kept, and it is not searched), and one that a peer's compression or encryption hid are not found: a recording
     * where a layer is named by [Protocol.bytesEncoding] is answered by [CouldNotCheck] instead. A person should still look before
     * it is shared.
     */
    public class Done<out F : Any> internal constructor(
        public val recording: ReadBack.Replayable,
        public val why: F,
        public val overwritten: ByteCount,
        public val searched: List<SecretForm>,
    ) : Scrubbed<F> {
        override fun toString(): String = "Scrubbed.Done(${overwritten.inWholeBytes} B overwritten, searched $searched)"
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

    /**
     * Some of what the recording holds could not be searched, so no recording is made and nothing can be called scrubbed: the
     * file keeps its label [RecordingLabel.RealBytes], and CI refuses it as before. [places] says where it could not look.
     */
    public class CouldNotCheck internal constructor(
        public val places: List<NotSearched>,
    ) : Scrubbed<Nothing> {
        override fun toString(): String = "Scrubbed.CouldNotCheck($places)"
    }
}

/** A place [scrubbed] could not look for secrets. */
public sealed interface NotSearched {
    /** What the peer sent to [where] is written by a layer ([by]: `HPACK`, `permessage-deflate`) that encodes it: a secret is not there as plain bytes. */
    public class Encoded internal constructor(
        public val where: Where.Session,
        public val by: String,
    ) : NotSearched {
        override fun toString(): String = "NotSearched.Encoded($where by $by)"
    }

    /** The text of the failure recorded at [at] held a secret and its class cannot be kept: the file holds a stand-in with the text overwritten. */
    public class FailureText internal constructor(
        public val at: Nanos,
    ) : NotSearched {
        override fun toString(): String = "NotSearched.FailureText(at ${at.raw})"
    }

    /**
     * A secret you named is in the bytes [where] sent, which the recording keeps ([com.ditchoom.sansio.SentBytes.Keep]): the machine
     * wrote it itself (from its settings), so overwriting it would leave a file that says otherwise than the machine writes, and
     * playing it would differ. It is not overwritten, and the file is not called scrubbed.
     */
    public class SentSecretKept internal constructor(
        public val where: Where.Session,
    ) : NotSearched {
        override fun toString(): String = "NotSearched.SentSecretKept($where)"
    }

    /**
     * A secret you named is in no place the recording shows, and [where] sent bytes: it may be a secret from the settings that the
     * machine wrote, and only a checksum of what it wrote is in the file (a short one that can be guessed offline).
     */
    public class SentSecret internal constructor(
        public val where: Where.Session,
    ) : NotSearched {
        override fun toString(): String = "NotSearched.SentSecret($where)"
    }
}

/**
 * [recording] with known [secrets] (and, if [contents] says so, the contents of calls) overwritten by `x` of the same length,
 * played again, and answered only when [check] still fails the same way ([Verdict.Fails] values equal); otherwise
 * [Scrubbed.Changed] says what the check saw instead.
 *
 * What is searched, for each secret in each [SecretForm] (plain, percent-encoded, base64 at its three alignments): the bytes the
 * peer sent, as one stream per connection, so a secret cut between two arrivals (anywhere) is found; the parts of a call, as
 * one; the text of a failure. What is NOT found: a secret that went through a hash, a compression or an encryption (a checksum
 * of the bytes we sent is kept in the file; HTTP/2 header compression, a TLS record or a gzip body hides the secret), and a secret
 * you did not name. Where it cannot look it says so ([Scrubbed.CouldNotCheck]) and the file is not called scrubbed: a protocol
 * names its encoding layers ([Protocol.bytesEncoding]), a failure of a protocol's own class is kept as a stand-in, and a secret
 * found nowhere while the machine sent bytes may be in a checksum.
 *
 * ```
 * when (val s = scrubbed(read, Http1Protocol(memory), Secrets.of("Bearer 3f9c2a", "sid=88f1"), check = ::sameFailure)) {
 *     is Scrubbed.Done -> save(s.recording.encode(memory))
 *     is Scrubbed.Changed -> error("the secrets matter to the failure: ${s.was} became ${s.now}")
 *     is Scrubbed.NotFailing -> error("nothing to keep")
 *     is Scrubbed.CouldNotCheck -> error("not searched, so not shared: ${s.places}")
 * }
 * ```
 */
public fun <F : Any> scrubbed(
    recording: ReadBack.Replayable,
    protocol: Protocol,
    secrets: Secrets,
    contents: ScrubContents = ScrubContents.Keep,
    memory: BufferFactory = BufferFactory.managed(),
    tail: Duration = Duration.ZERO,
    check: (Played) -> Verdict<F>,
): Scrubbed<F> {
    val trials = Trials(protocol, memory, tail, check)
    val whole = recording.recorder.recording()
    val first = trials.verdict(whole)
    if (first !is Verdict.Fails) return Scrubbed.NotFailing()
    val edited = whole.edit(memory, RecordingEdit.Scrub(secrets, contents))
    try {
        val after = trials.verdict(edited.recording)
        if (after != first) return Scrubbed.Changed(first.why, after)
        val notSearched = notSearched(whole, protocol.bytesEncoding, edited.scrub)
        if (notSearched.isNotEmpty()) return Scrubbed.CouldNotCheck(notSearched)
        val played = play(edited.recording, protocol, memory, tail)
        try {
            val rebased = edited.recording.edit(memory, RecordingEdit.AnsweredBy(played.replayedRecording(), played::recordedSession))
            try {
                val out = rebased.recording.toReadBack(memory, recording.connections, recording.began, RecordingLabel.Scrubbed)
                return Scrubbed.Done(out, first.why, edited.overwritten, edited.scrub.searched)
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

/** Where a scrub of [whole] could not look: sessions whose arrivals a layer encodes, failure texts it could only restate, sessions that may have sent a secret. */
private fun notSearched(
    whole: Recording<out Replayable>,
    encoding: BytesEncoding,
    findings: ScrubFindings,
): List<NotSearched> {
    val out = ArrayList<NotSearched>()
    val arrived = LinkedHashSet<Where.Session>()
    val sent = LinkedHashSet<Where.Session>()
    val kept = HashSet<Where.Session>()
    for (r in whole.all) {
        when (val f = r.fact) {
            is Arrived -> if (f.size > 0) arrived += f.at
            is BytesSent -> kept += f.at
            is FlushEnded -> if (f.wrote > 0) sent += f.at
            else -> Unit
        }
    }
    when (encoding) {
        BytesEncoding.Plain -> Unit
        is BytesEncoding.Layer -> for (at in arrived) out += NotSearched.Encoded(at, encoding.name)
    }
    for (at in findings.failureTexts) out += NotSearched.FailureText(at)
    for (at in findings.sentSecret) out += NotSearched.SentSecretKept(at)
    // Where the bytes written are kept they were searched; where only a checksum is, a secret found nowhere may be in it.
    if (findings.unmatched.size > 0) for (at in sent) if (at !in kept) out += NotSearched.SentSecret(at)
    return out
}
