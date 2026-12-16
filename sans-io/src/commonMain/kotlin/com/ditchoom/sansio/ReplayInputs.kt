@file:OptIn(InternalBufferApi::class)

package com.ditchoom.sansio

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.describe
import kotlin.concurrent.atomics.AtomicBoolean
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
    public val now: Nanos,
    public val rung: RungName,
) : ReplayInput(at) {
    override fun write(out: FactWriter) {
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
    public val now: Nanos,
    public val mark: Mark,
    public val kept: Int,
    private val copy: ByteSegments,
    public val size: Int,
) : ReplayInput(at),
    HoldsBytes {
    private val freed = AtomicBoolean(false)

    override val held: ByteCount get() = size.bytes

    /** Writes the new bytes to [out]. */
    public fun writeTo(out: WriteBuffer) {
        if (size > 0) copy.forEachRun { out.write(it, it.position(), it.remaining()) }
    }

    override fun release() {
        if (size > 0 && freed.compareAndSet(expectedValue = false, newValue = true)) copy.close()
    }

    override fun write(out: FactWriter) {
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
    public val now: Nanos,
) : ReplayInput(at) {
    override fun write(out: FactWriter): Unit = out.put("now", now.raw)
}

/** The machine asked for room to write in the turn under way, and there was [room] bytes of it. */
@ExperimentalSansIoApi
public class RoomGiven internal constructor(
    at: Where.Session,
    public val room: Int,
) : ReplayInput(at) {
    override fun write(out: FactWriter): Unit = out.put("room", room)
}

/** The machine offered a body of [size] bytes to link behind its output, and the link took it ([answer]). */
@ExperimentalSansIoApi
public class LinkAnswered internal constructor(
    at: Where.Session,
    public val size: Long,
    public val answer: Put,
) : ReplayInput(at) {
    override fun write(out: FactWriter) {
        out.put("size", size.bytes)
        out.put("answer", Shown(answer.toString()))
    }
}

/** The pump told the machine its link ended with [end], at [now]. */
@ExperimentalSansIoApi
public class LinkEnded internal constructor(
    at: Where.Session,
    public val now: Nanos,
    public val end: Failure,
) : ReplayInput(at) {
    override fun write(out: FactWriter) {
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
 * The app submitted the operation at place [seq]: [call] is what it asked. Holds the call's copies, counted in the
 * recorder's budget; prints only its kind and sizes. A [CallParts.None] call could not say what it was.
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

/** A holder let go of [bytes] of what the machine kept with the [credit]th credit it made (numbered in the order it made them). Any thread. */
@ExperimentalSansIoApi
public class Released internal constructor(
    at: Where.Session,
    public val credit: Int,
    public val bytes: Long,
) : ReplayInput(at) {
    override fun write(out: FactWriter) {
        out.put("credit", credit)
        out.put("bytes", bytes.bytes)
    }
}

// ── what the machine answered, to compare ────────────────────────────────────────────────────────────────────────────────

/** The machine answered an offer of bytes with [want]. */
@ExperimentalSansIoApi
public class Wanted internal constructor(
    at: Where.Session,
    public val want: Want,
) : ReplayAnswer(at) {
    override fun write(out: FactWriter): Unit = out.put("want", Shown(want.toString()))
}

/**
 * A turn of output ended: the machine wrote [wrote] bytes, cut them [cuts] times and linked [links] bodies, [hash] is
 * what it wrote (the bytes, where they were cut and with what mark), and it answered [next].
 */
@ExperimentalSansIoApi
public class FlushEnded internal constructor(
    at: Where.Session,
    public val wrote: Int,
    public val cuts: Int,
    public val links: Int,
    public val hash: Long,
    public val next: Next,
) : ReplayAnswer(at) {
    override fun write(out: FactWriter) {
        out.put("wrote", wrote.bytes)
        out.put("cuts", cuts)
        out.put("links", links)
        out.put("hash", hash)
        out.put("next", Shown(next.toString()))
    }
}
