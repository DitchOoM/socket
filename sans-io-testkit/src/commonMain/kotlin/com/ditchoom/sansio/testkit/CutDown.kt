package com.ditchoom.sansio.testkit

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.sansio.Arrived
import com.ditchoom.sansio.FlushBegan
import com.ditchoom.sansio.Protocol
import com.ditchoom.sansio.ReadBack
import com.ditchoom.sansio.Recording
import com.ditchoom.sansio.RecordingEdit
import com.ditchoom.sansio.ReplayFact
import com.ditchoom.sansio.Replayable
import com.ditchoom.sansio.Reserved
import com.ditchoom.sansio.Shape
import com.ditchoom.sansio.Where
import com.ditchoom.sansio.edit
import com.ditchoom.sansio.shape
import com.ditchoom.sansio.toReadBack
import kotlin.time.Duration

/**
 * What a check made of a played recording: [Passes], or [Fails] and says how, in a value that is the same for the same
 * failure (`==`): the answer a call got, a typed error, a number. The way a failure is the same is decided by comparing these
 * values, never text; use a data class, an object or a number, not a message.
 *
 * ```
 * { played -> if (played.calls.firstOrNull()?.answer == 1241L) Verdict.Passes else Verdict.Fails(played.calls.firstOrNull()?.answer) }
 * ```
 */
public sealed interface Verdict<out F : Any> {
    /** The check holds: nothing fails. */
    public object Passes : Verdict<Nothing> {
        override fun toString(): String = "Passes"
    }

    /** The check fails, in the way [why] says. */
    public class Fails<out F : Any>(
        public val why: F,
    ) : Verdict<F> {
        override fun equals(other: Any?): Boolean = other is Fails<*> && other.why == why

        override fun hashCode(): Int = why.hashCode()

        override fun toString(): String = "Fails($why)"
    }
}

/**
 * How much work [shrinkRecording] may do: at most [maxTries] plays of a shorter recording. The first play (to see the failure) and the
 * last (to write the answers the cut recording follows) are not counted.
 */
public class CutLimits(
    public val maxTries: Int,
) {
    init {
        if (maxTries !in 1..MAX) throw CutLimitOutOfRange(maxTries)
    }

    override fun toString(): String = "CutLimits($maxTries tries)"

    public companion object {
        private const val MAX = 100_000

        /** 400 tries: each is one play, a few milliseconds for a recording of a few thousand facts. */
        public val Default: CutLimits = CutLimits(400)
    }
}

/** [CutLimits] was given [maxTries] outside 1 to 100 000. */
public class CutLimitOutOfRange(
    public val maxTries: Int,
) : IllegalArgumentException() {
    override fun toString(): String = "CutLimitOutOfRange($maxTries)"
}

/** Why a cut stopped. */
public sealed interface Stopped {
    /** Nothing more could be left out: every change it knows was tried on the smallest recording it found. */
    public object Finished : Stopped {
        override fun toString(): String = "Finished"
    }

    /** The limit was reached after [tries] tries: a smaller recording may exist. */
    public class AtLimit(
        public val tries: Int,
    ) : Stopped {
        override fun toString(): String = "AtLimit($tries tries)"
    }
}

/** What [shrinkRecording] answered. */
public sealed interface CutDown<out F : Any> {
    /**
     * The smallest recording found that fails the same way ([why]): it follows itself when played, so a test that replays it
     * ends the same. [stopped] says whether the limit ended the search. It holds copies: [ReadBack.Replayable.release] gives them back.
     */
    public class Cut<out F : Any> internal constructor(
        public val recording: ReadBack.Replayable,
        public val why: F,
        public val before: Shape,
        public val after: Shape,
        public val tries: Int,
        public val stopped: Stopped,
    ) : CutDown<F> {
        override fun toString(): String = "CutDown.Cut($before -> $after, $tries tries, $stopped)"
    }

    /** The check passes on the recording as it is: there is no failure to keep. */
    public class NotFailing internal constructor() : CutDown<Nothing> {
        override fun toString(): String = "CutDown.NotFailing"
    }
}

/**
 * From a recording that fails [check] to the smallest one found that still fails it the same way (the [Verdict.Fails] value
 * is equal). It leaves out, in this order and as long as the failure stays: everything after a point, other connections,
 * calls, quiet time, and the cuts between pieces that arrived, and goes round again while that helps. The work is
 * deterministic and bounded by [limits]. Every attempt's copies are given back; the answer's are the caller's.
 *
 * Each play gets a fresh player of [protocol]. [check] looks at the played calls and must not throw because a call is
 * missing: a recording without it does not fail the same way (`played.calls.firstOrNull()`).
 *
 * ```
 * val cut = shrinkRecording(read, Http1Protocol(memory)) { played ->
 *     val answer = played.calls.firstOrNull()?.answer
 *     if (answer == "200") Verdict.Passes else Verdict.Fails(answer)
 * }
 * if (cut is CutDown.Cut) println("${cut.before} -> ${cut.after}, stopped: ${cut.stopped}")
 * ```
 */
public fun <F : Any> shrinkRecording(
    recording: ReadBack.Replayable,
    protocol: Protocol,
    memory: BufferFactory = BufferFactory.managed(),
    limits: CutLimits = CutLimits.Default,
    tail: Duration = Duration.ZERO,
    check: (Played) -> Verdict<F>,
): CutDown<F> = Cutting(recording, protocol, memory, limits, tail, check).run()

/** Plays recordings with a fresh player each and answers the check's verdict, giving every play back. */
internal class Trials<F : Any>(
    private val protocol: Protocol,
    private val memory: BufferFactory,
    private val tail: Duration,
    private val check: (Played) -> Verdict<F>,
) {
    fun verdict(recording: Recording<out Replayable>): Verdict<F> {
        val played = play(recording, protocol, memory, tail)
        try {
            return check(played)
        } finally {
            played.close()
        }
    }
}

private class Cutting<F : Any>(
    private val file: ReadBack.Replayable,
    private val protocol: Protocol,
    private val memory: BufferFactory,
    private val limits: CutLimits,
    private val tail: Duration,
    check: (Played) -> Verdict<F>,
) {
    private val trials = Trials(protocol, memory, tail, check)
    private val owners = ArrayList<com.ditchoom.sansio.Edited>()
    private lateinit var current: Recording<out Replayable>
    private lateinit var target: Verdict.Fails<F>
    private var tries = 0
    private var hitLimit = false

    fun run(): CutDown<F> {
        val whole = file.recorder.recording()
        val first = trials.verdict(whole)
        if (first !is Verdict.Fails) return CutDown.NotFailing()
        target = first
        current = whole
        val before = whole.shape()
        try {
            do {
                val progressed = round()
            } while (progressed && !hitLimit)
            val last = current
            val played = play(last, protocol, memory, tail)
            try {
                val rebased = last.edit(memory, RecordingEdit.AnsweredBy(played.replayedRecording(), played::recordedSession))
                try {
                    val out = rebased.recording.toReadBack(memory, file.connections, file.began, file.label)
                    return CutDown.Cut(
                        out,
                        target.why,
                        before,
                        out.recorder.recording().shape(),
                        tries,
                        if (hitLimit) Stopped.AtLimit(tries) else Stopped.Finished,
                    )
                } finally {
                    rebased.release()
                }
            } finally {
                played.close()
            }
        } finally {
            for (o in owners) o.release()
        }
    }

    /** One try: [edit] of the current recording, kept when it fails the same way. */
    private fun keeps(edit: RecordingEdit): Boolean {
        if (tries >= limits.maxTries) {
            hitLimit = true
            return false
        }
        tries++
        val edited = current.edit(memory, edit)
        val verdict =
            try {
                trials.verdict(edited.recording)
            } catch (e: Throwable) {
                edited.release()
                throw e
            }
        if (verdict != target) {
            edited.release()
            return false
        }
        owners += edited
        current = edited.recording
        return true
    }

    private fun facts(): List<ReplayFact> = current.all.map { it.fact }.filterIsInstance<ReplayFact>()

    private fun round(): Boolean {
        var progressed = false
        progressed = tail() or progressed
        progressed = sessions() or progressed
        progressed = calls() or progressed
        progressed = quiet() or progressed
        progressed = chunks() or progressed
        progressed = turns() or progressed
        progressed = joins() or progressed
        return progressed
    }

    /** Everything after a point: the earliest point after which the failure still happens. */
    private fun tail(): Boolean {
        var hi = facts().size
        var lo = 1
        var progressed = false
        while (lo < hi && !hitLimit) {
            val mid = (lo + hi) / 2
            if (keeps(RecordingEdit.KeepFirst(mid))) {
                hi = mid
                progressed = true
            } else {
                lo = mid + 1
            }
        }
        return progressed
    }

    private fun sessions(): Boolean {
        var progressed = false
        val names = LinkedHashSet<Where.Session>()
        for (f in facts()) names += f.at
        for (s in names) {
            if (names.size < 2 || hitLimit) break
            if (keeps(RecordingEdit.DropSession(s))) progressed = true
        }
        return progressed
    }

    private fun calls(): Boolean {
        var progressed = false
        val places = ArrayList<Pair<Where.Session, Long>>()
        for (f in facts()) if (f is Reserved) places += f.at to f.seq
        // Highest place first: leaving one out moves the later places only.
        for ((s, seq) in places.asReversed()) {
            if (hitLimit) break
            if (keeps(RecordingEdit.DropCall(s, seq))) progressed = true
        }
        return progressed
    }

    private fun quiet(): Boolean {
        var progressed = false
        val all = current.all.filter { it.fact is ReplayFact }
        val gaps = ArrayList<Pair<Int, Long>>()
        for (i in 1 until all.size) {
            val gap = all[i].at.raw - all[i - 1].at.raw
            if (gap > 0) gaps += i to gap
        }
        for ((i, _) in gaps.sortedByDescending { it.second }) {
            if (hitLimit) break
            if (keeps(RecordingEdit.ShortenGap(i, Duration.ZERO))) progressed = true
        }
        return progressed
    }

    /** Each arrival (and the answer it got) the failure does not need. */
    private fun chunks(): Boolean {
        var progressed = false
        var i = 0
        while (i < facts().size && !hitLimit) {
            if (facts()[i] is Arrived && keeps(RecordingEdit.DropArrival(i))) progressed = true else i++
        }
        return progressed
    }

    /** Each turn of output the failure does not need. */
    private fun turns(): Boolean {
        var progressed = false
        var i = 0
        while (i < facts().size && !hitLimit) {
            if (facts()[i] is FlushBegan && keeps(RecordingEdit.DropTurn(i))) progressed = true else i++
        }
        return progressed
    }

    /** Whether the arrival at [i] has a next arrival of its session with nothing else of that session between. */
    private fun joinable(i: Int): Boolean {
        val all = facts()
        val a = all[i]
        if (a !is Arrived) return false
        for (j in i + 1 until all.size) {
            val f = all[j]
            if (f.at != a.at) continue
            return f is Arrived
        }
        return false
    }

    private fun joins(): Boolean {
        var progressed = false
        var i = 0
        while (i < facts().size && !hitLimit) {
            if (joinable(i) && keeps(RecordingEdit.JoinArrivals(i))) {
                progressed = true
            } else {
                i++
            }
        }
        return progressed
    }
}
