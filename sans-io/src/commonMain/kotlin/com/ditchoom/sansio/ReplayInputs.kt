@file:OptIn(InternalBufferApi::class)

package com.ditchoom.sansio

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.forEachRunInPlace
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.describe
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.decrementAndFetch
import kotlin.time.Duration

/**
 * What a session's replay recording keeps ([Replay.Inputs]): every input its machine saw, in the order it saw them, and
 * what the machine answered, to compare. Real data: the bytes and the calls are kept as they were, and no fact prints them.
 */
@ExperimentalSansIoApi
public sealed interface ReplayTraced : Observed

/**
 * The layer of a session's replay inputs: `Replaying.of(recorder, clock, memory)` keeps this layer's facts. It is not a level
 * of `observe`: the bytes are real and may have no gaps, so a recording of them is made by `withReplay` alone and a
 * recording read with `of(Replay)`.
 */
@ExperimentalSansIoApi
public object Replay : Layer<ReplayTraced>("Replay", { it is ReplayTraced })

/** Everything in a replay recording: an [ReplayInput] a replay feeds back, or a [ReplayAnswer] it compares. */
@ExperimentalSansIoApi
public sealed class ReplayFact(
    final override val at: Where.Session,
) : Fact(),
    ReplayTraced {
    final override val level: Level get() = Level.Debug
}

/**
 * Something the machine of [at] was given, or the app did to its session. A replay feeds it back, in the order recorded;
 * [now] is the reading of the transport's clock the machine saw, or zero for what the app did on its own thread (its
 * moment is the recorder's stamp, [Recorded.at]).
 */
@ExperimentalSansIoApi
public sealed class ReplayInput(
    at: Where.Session,
) : ReplayFact(at)

/** What the machine answered, kept to compare a replay's answers with: never fed back. */
@ExperimentalSansIoApi
public sealed class ReplayAnswer(
    at: Where.Session,
) : ReplayFact(at)

// ── the link, as the pump hands it to the session ────────────────────────────────────────────────────────────────────

/** A dial's answer was a link, at [now]: [rung] says which of a chain's. The first flush follows. */
@ExperimentalSansIoApi
public class LinkOpened internal constructor(
    at: Where.Session,
    override val link: LinkNumber,
    public val now: Nanos,
    public val rung: RungName,
) : ReplayInput(at),
    LinkFact {
    override fun write(out: FactWriter) {
        out.put("link", link.raw)
        out.put("now", now.raw)
        out.put("rung", Shown(rung.text))
    }
}

/**
 * Bytes arrived for the machine at [now]: the [size] bytes that are new, after [kept] that the machine left unread from the
 * offer before ([mark] ends the offer). Holds a copy of the bytes, counted in the recorder's budget; never prints them.
 */
@ExperimentalSansIoApi
public class Arrived internal constructor(
    at: Where.Session,
    override val link: LinkNumber,
    public val now: Nanos,
    public val mark: Mark,
    public val kept: Int,
    private val copy: ByteSegments,
    public val size: Int,
) : ReplayInput(at),
    LinkFact,
    HoldsBytes {
    private val freed = AtomicBoolean(false)

    /** Who still needs the copy: the recording, and whoever hides a secret in it now. The last one gives it back. */
    private val holders = AtomicInt(1)

    override val held: ByteCount get() = size.bytes

    /** The memory [copy] keeps from its factory. */
    internal val pinned: Long = copy.pinned()

    /** Writes the new bytes to [out]. */
    public fun writeTo(out: WriteBuffer) {
        if (size > 0) copy.forEachRunInPlace { out.write(it, it.position(), it.remaining()) }
    }

    /** Runs [change] on the copy while it is there; not at all once the recording gave it back. */
    internal inline fun changed(change: () -> Unit) {
        while (true) {
            val now = holders.load()
            if (now == 0) return
            if (holders.compareAndSet(now, now + 1)) break
        }
        change()
        letGo()
    }

    private fun letGo() {
        if (holders.decrementAndFetch() == 0) copy.close()
    }

    override fun release() {
        if (size > 0 && freed.compareAndSet(expectedValue = false, newValue = true)) letGo()
    }

    override fun write(out: FactWriter) {
        out.put("link", link.raw)
        out.put("now", now.raw)
        out.put("mark", Shown(mark.toString()))
        out.put("kept", kept)
        out.put("bytes", size.bytes)
    }
}

/** The pump began a turn of output at [now]: [Machine.onFlush] follows. What happens inside it is kept until [FlushEnded]. */
@ExperimentalSansIoApi
public class FlushBegan internal constructor(
    at: Where.Session,
    override val link: LinkNumber,
    public val now: Nanos,
) : ReplayInput(at),
    LinkFact {
    override fun write(out: FactWriter) {
        out.put("link", link.raw)
        out.put("now", now.raw)
    }
}

/** The machine asked for room to write in the turn under way, and there was [room] bytes of it. */
@ExperimentalSansIoApi
public class RoomGiven internal constructor(
    at: Where.Session,
    override val link: LinkNumber,
    public val room: Int,
) : ReplayInput(at),
    LinkFact {
    override fun write(out: FactWriter) {
        out.put("link", link.raw)
        out.put("room", room)
    }
}

/**
 * Every receive chunk of the link was held while the turn under way ran, so nothing the peer sends could arrive: the machine's outlet said
 * [Outlet.readsStarved]. Kept at the start of a turn it is true in, and not at all in a turn it is false in; a replay gives the same turn the
 * same answer. A recording older than format 10 has none ([Lack.StarvedReads]).
 */
@ExperimentalSansIoApi
public class ReadsStarved internal constructor(
    at: Where.Session,
    override val link: LinkNumber,
) : ReplayInput(at),
    LinkFact {
    override fun write(out: FactWriter): Unit = out.put("link", link.raw)
}

/**
 * The turn under way took the [count] oldest operations that waited, those given up among them: what was submitted after that is for a
 * later turn. [places] are all it met, in the order the machine did, with those that waited from an offline pass before the others; a file
 * older than format 9 does not say them. A turn that took none does not say so.
 */
@ExperimentalSansIoApi
public class CallsTaken internal constructor(
    at: Where.Session,
    override val link: LinkNumber,
    public val count: Int,
    public val places: TakenPlaces,
) : ReplayInput(at),
    LinkFact {
    override fun write(out: FactWriter) {
        out.put("link", link.raw)
        out.put("count", count)
        out.put("places", Shown(places.toString()))
    }
}

/**
 * The turn under way was the first to see that the app had asked the session to end, within [within] of then, aborting with [code]. The
 * asking itself ([CloseAsked]) is told before it takes effect: turns can lie between the two. A turn looks once, as it begins; one that
 * finds the close before the link reached the protocol machine aborts the link.
 */
@ExperimentalSansIoApi
public class CloseSeen internal constructor(
    at: Where.Session,
    override val link: LinkNumber,
    public val within: Duration,
    public val code: EndCode,
) : ReplayInput(at),
    LinkFact {
    override fun write(out: FactWriter) {
        out.put("link", link.raw)
        out.put("within", within)
        out.put("code", Shown(code.describe()))
    }
}

/** The machine offered a body of [size] bytes to link behind its output, and the link took it ([answer]). */
@ExperimentalSansIoApi
public class LinkAnswered internal constructor(
    at: Where.Session,
    override val link: LinkNumber,
    public val size: Long,
    public val answer: Put,
) : ReplayInput(at),
    LinkFact {
    override fun write(out: FactWriter) {
        out.put("link", link.raw)
        out.put("size", size.bytes)
        out.put("answer", Shown(answer.toString()))
    }
}

/** The pump told the machine its link ended with [end], at [now]. */
@ExperimentalSansIoApi
public class LinkEnded internal constructor(
    at: Where.Session,
    override val link: LinkNumber,
    public val now: Nanos,
    public val end: Failure,
) : ReplayInput(at),
    LinkFact {
    override fun write(out: FactWriter) {
        out.put("link", link.raw)
        out.put("now", now.raw)
        out.put("end", end)
    }
}

/** A dial was over, at [now], answering [end]: how a link ended, or why none was made (the typed failure of a refused dial). */
@ExperimentalSansIoApi
public class DialAnswered internal constructor(
    at: Where.Session,
    public val now: Nanos,
    public val end: Failure,
) : ReplayInput(at) {
    override fun write(out: FactWriter) {
        out.put("now", now.raw)
        out.put("end", end)
    }
}

/**
 * What the session's reconnect plan said of the end the last [DialAnswered] told. The plan is the app's code and may look at more than a
 * recording keeps of an end (its class), so a replay does not ask it: it takes [decision].
 */
@ExperimentalSansIoApi
public class RedialDecided internal constructor(
    at: Where.Session,
    public val decision: ReconnectDecision,
) : ReplayInput(at) {
    override fun write(out: FactWriter): Unit = out.put("decision", Shown(decision.toString()))
}

// ── the app, on its own threads ───────────────────────────────────────────────────────────────────────────────────────

/** The app took place [seq] for an operation. */
@ExperimentalSansIoApi
public class Reserved internal constructor(
    at: Where.Session,
    public val seq: Long,
) : ReplayInput(at) {
    override fun write(out: FactWriter): Unit = out.put("seq", seq)
}

/**
 * What the operation at place [seq] asks: [call]. Told with its place, before the app queues it; [CallsTaken] and [OfflinePassBegan] say
 * when the lane took it, and one that neither names was never taken (a file older than format 9 has this where the app queued it). Holds
 * the call's copies, counted in the recorder's budget; prints only its kind and sizes. A [CallParts.None] call could not say what it was.
 */
@ExperimentalSansIoApi
public class Submitted internal constructor(
    at: Where.Session,
    public val seq: Long,
    public val call: CallParts,
) : ReplayInput(at),
    HoldsBytes {
    override val held: ByteCount get() = call.held

    override fun release(): Unit = call.release()

    override fun write(out: FactWriter) {
        out.put("seq", seq)
        out.put("call", Shown(call.toString()))
    }
}

/**
 * The app is about to stop waiting for place [seq], or to give its operation up: [Abandoned] or [QueuedCancelled] says what came of it. What
 * the lane did in between may stand between the two.
 */
@ExperimentalSansIoApi
public class Leaving internal constructor(
    at: Where.Session,
    public val seq: Long,
) : ReplayInput(at) {
    override fun write(out: FactWriter): Unit = out.put("seq", seq)
}

/** The app stopped waiting for place [seq]; the session answered [settle]. */
@ExperimentalSansIoApi
public class Abandoned internal constructor(
    at: Where.Session,
    public val seq: Long,
    public val settle: Settle,
) : ReplayInput(at) {
    override fun write(out: FactWriter) {
        out.put("seq", seq)
        out.put("settle", Shown(settle.toString()))
    }
}

/** The app gave up the queued operation at place [seq]; the session answered [cancel]. */
@ExperimentalSansIoApi
public class QueuedCancelled internal constructor(
    at: Where.Session,
    public val seq: Long,
    public val cancel: QueuedCancel,
) : ReplayInput(at) {
    override fun write(out: FactWriter) {
        out.put("seq", seq)
        out.put("cancel", Shown(cancel.toString()))
    }
}

/** The session's store had settled the append at [place] ([StorePlace.raw]) as [how]: the lane saw it now. */
@ExperimentalSansIoApi
public class StoreAnswered internal constructor(
    at: Where.Session,
    public val place: Long,
    public val how: Settlement,
) : ReplayInput(at) {
    override fun write(out: FactWriter) {
        out.put("place", place)
        out.put("how", Shown(how.toString()))
    }
}

/**
 * With no link up, the lane began an offline pass at [now] ([Op.offline]) over the [taking] oldest operations it had not asked yet, and
 * those whose store answered or whose time came. [places] are those new ones, in the order they were asked, so it is told once they were;
 * a file older than format 9 does not say them, and has this before the pass. The pass a session makes as it ends is not kept: its end makes it.
 */
@ExperimentalSansIoApi
public class OfflinePassBegan internal constructor(
    at: Where.Session,
    public val now: Nanos,
    public val taking: Int,
    public val places: TakenPlaces,
) : ReplayInput(at) {
    override fun write(out: FactWriter) {
        out.put("now", now.raw)
        out.put("taking", taking)
        out.put("places", Shown(places.toString()))
    }
}

/** The app asked the session to end within [within], aborting with [code] if the link is still up then. */
@ExperimentalSansIoApi
public class CloseAsked internal constructor(
    at: Where.Session,
    public val within: Duration,
    public val code: EndCode,
) : ReplayInput(at) {
    override fun write(out: FactWriter) {
        out.put("within", within)
        out.put("code", Shown(code.describe()))
    }
}

/**
 * The machine took back [bytes] that holders let go of since the last time, of what it kept with the [credit]th credit it made on [link],
 * counted from zero on each link. In a file older than format 9: one holder let go of them, on any thread.
 */
@ExperimentalSansIoApi
public class Released internal constructor(
    at: Where.Session,
    override val link: LinkNumber,
    public val credit: Int,
    public val bytes: Long,
) : ReplayInput(at),
    LinkFact {
    override fun write(out: FactWriter) {
        out.put("link", link.raw)
        out.put("credit", credit)
        out.put("bytes", bytes.bytes)
    }
}

/**
 * The ring numbered [ring] (in the order the session's rings were made) had place [seq] settled as [how]: the app gave a received
 * message back (its handler returned or gave up), which lets the machine send what it owed for it (an acknowledgement). Told as the lane
 * saw it, or on the app's thread when the ring did not hold the place any more.
 */
@ExperimentalSansIoApi
public class MessageHandled internal constructor(
    at: Where.Session,
    public val ring: Int,
    public val seq: Long,
    public val how: Settlement,
) : ReplayInput(at) {
    override fun write(out: FactWriter) {
        out.put("ring", ring)
        out.put("seq", seq)
        out.put("how", Shown(how.toString()))
    }
}

/**
 * The machine drew [size] random bytes (a draw of an int is 4). Holds a copy of the values, counted in the recorder's budget;
 * never prints them: a key or a mask is real data.
 */
@ExperimentalSansIoApi
public class RandomUsed internal constructor(
    at: Where.Session,
    private val copy: ByteSegments,
    public val size: Int,
) : ReplayInput(at),
    HoldsBytes {
    private val freed = AtomicBoolean(false)

    override val held: ByteCount get() = size.bytes

    /** The memory [copy] keeps from its factory. */
    internal val pinned: Long = copy.pinned()

    /** Writes the values drawn to [out]. */
    public fun writeTo(out: WriteBuffer) {
        if (size > 0) copy.forEachRunInPlace { out.write(it, it.position(), it.remaining()) }
    }

    override fun release() {
        if (size > 0 && freed.compareAndSet(expectedValue = false, newValue = true)) copy.close()
    }

    override fun write(out: FactWriter): Unit = out.put("bytes", size.bytes)
}

// ── what the machine answered, to compare ────────────────────────────────────────────────────────────────────────────────

/** The machine answered an offer of bytes with [want]. */
@ExperimentalSansIoApi
public class Wanted internal constructor(
    at: Where.Session,
    override val link: LinkNumber,
    public val want: Want,
) : ReplayAnswer(at),
    LinkFact {
    override fun write(out: FactWriter) {
        out.put("link", link.raw)
        out.put("want", Shown(want.toString()))
    }
}

/**
 * A turn of output ended: the machine wrote [wrote] bytes, cut them [cuts] times and linked [links] bodies, [hash] is
 * what it wrote (the bytes, where they were cut and with what mark), and it answered [next].
 */
@ExperimentalSansIoApi
public class FlushEnded internal constructor(
    at: Where.Session,
    override val link: LinkNumber,
    public val wrote: Int,
    public val cuts: Int,
    public val links: Int,
    public val hash: Long,
    public val next: Next,
) : ReplayAnswer(at),
    LinkFact {
    override fun write(out: FactWriter) {
        out.put("link", link.raw)
        out.put("wrote", wrote.bytes)
        out.put("cuts", cuts)
        out.put("links", links)
        out.put("hash", hash)
        out.put("next", Shown(next.toString()))
    }
}

/** An offline pass ended: [settled] operations settled in it, the others stay queued. */
@ExperimentalSansIoApi
public class OfflinePassEnded internal constructor(
    at: Where.Session,
    public val settled: Int,
) : ReplayAnswer(at) {
    override fun write(out: FactWriter): Unit = out.put("settled", settled)
}

/**
 * What the machine wrote in the turn that the next [FlushEnded] ends, byte for byte, in the order it is sent: its writes, with each
 * body it linked where it was linked. Kept only when the recording asked ([SentBytes.Keep]); a replay says the first byte that
 * differs. Holds a copy, counted in the recorder's budget; never prints it.
 */
@ExperimentalSansIoApi
public class BytesSent internal constructor(
    at: Where.Session,
    override val link: LinkNumber,
    private val copy: ByteSegments,
    public val size: Int,
) : ReplayAnswer(at),
    LinkFact,
    HoldsBytes {
    private val freed = AtomicBoolean(false)

    override val held: ByteCount get() = size.bytes

    /** The memory [copy] keeps from its factory. */
    internal val pinned: Long = copy.pinned()

    /** Writes the bytes to [out]. */
    public fun writeTo(out: WriteBuffer) {
        if (size > 0) copy.forEachRunInPlace { out.write(it, it.position(), it.remaining()) }
    }

    override fun release() {
        if (size > 0 && freed.compareAndSet(expectedValue = false, newValue = true)) copy.close()
    }

    override fun write(out: FactWriter) {
        out.put("link", link.raw)
        out.put("bytes", size.bytes)
    }
}
