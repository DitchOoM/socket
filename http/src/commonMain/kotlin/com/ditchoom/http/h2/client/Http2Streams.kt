@file:OptIn(
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
    com.ditchoom.http.InternalHttpApi::class,
    com.ditchoom.io.InternalIoApi::class,
    com.ditchoom.buffer.InternalBufferApi::class,
    kotlin.concurrent.atomics.ExperimentalAtomicApi::class,
    kotlinx.coroutines.ExperimentalCoroutinesApi::class,
)

package com.ditchoom.http.h2.client

import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.byteSegmentsOf
import com.ditchoom.http.ContentLengthMismatch
import com.ditchoom.http.ContentOutlet
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.FieldList
import com.ditchoom.http.FieldNotAllowed
import com.ditchoom.http.FieldRules
import com.ditchoom.http.MessageContent
import com.ditchoom.http.NotProcessed
import com.ditchoom.http.ReceivedHead
import com.ditchoom.http.RequestHead
import com.ditchoom.http.ResponseEvents
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.Trailers
import com.ditchoom.http.h2.ExtendedConnect
import com.ditchoom.http.h2.H2Code
import com.ditchoom.http.h2.H2Stream
import com.ditchoom.http.h2.H2StreamCode
import com.ditchoom.http.stopsRequestContent
import com.ditchoom.io.Deadline
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.ScopedReads
import com.ditchoom.io.ScopedSends
import com.ditchoom.io.pipe.PieceInbox
import com.ditchoom.io.pipe.StreamEnder
import com.ditchoom.io.pipe.TunnelPipe
import com.ditchoom.io.within
import com.ditchoom.outcome.DeadlinePassed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.LossKind
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.Put
import kotlinx.coroutines.CompletableDeferred
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.time.Duration

/** What the lane learned of the final response head. */
internal sealed interface HeadResult {
    class Arrived(
        val head: ResponseHead,
    ) : HeadResult

    class Failed(
        val failure: Failure,
    ) : HeadResult
}

/** How the connection answered a request that asked for a stream. */
internal sealed interface OpenResult {
    object Opened : OpenResult

    class Refused(
        val failure: Failure,
    ) : OpenResult
}

/** Whether a request still waits for its stream: the lane takes it, or its caller gives up first; whoever moves it first decides. */
private sealed interface Place {
    object Waiting : Place

    object Taken : Place

    object Abandoned : Place
}

/** The two halves of a stream, each over or not: the stream is over when both are. */
private sealed interface Halves {
    object Open : Halves

    object ResponseDone : Halves

    object RequestDone : Halves

    object Over : Halves
}

/** A reset a caller asked for, kept for the lane to write. */
internal sealed interface ResetAsk {
    object None : ResetAsk

    class Asked(
        val code: H2Code,
    ) : ResetAsk
}

/** What a stream is asked for: an ordinary request, or an extended CONNECT tunnel (RFC 8441). */
internal sealed interface Start {
    /** What the head was built from; [Built.Callers] for a tunnel, whose head is the caller's [ExtendedConnect]. */
    val built: Built

    class Plain(
        val request: RequestHead,
        override val built: Built,
    ) : Start

    class Tunnel(
        val connect: ExtendedConnect,
    ) : Start {
        override val built: Built get() = Built.Callers
    }
}

/** What the request's head was built from: the caller's own, or one with the connection's `Host` added (released with the stream). */
internal sealed interface Built {
    object Callers : Built

    class Hosted(
        val fields: FieldList,
    ) : Built
}

private sealed interface Taken {
    object Not : Taken

    class Is(
        val response: Http2Response,
    ) : Taken
}

private sealed interface Released {
    object Live : Released

    object Done : Released
}

/**
 * One request stream, as the lane and its callers share it: the lane's side is the stream's response events and request content
 * (the connection's [H2Client][com.ditchoom.http.h2.H2Client] calls them on its lane); the callers' side is [pipe], which carries the
 * response's pieces in place and the request's pieces lent as they are. No lock: the words the two sides share are atomics, and no
 * piece is wrapped or copied.
 */
@ExperimentalHttpApi
@ExperimentalIoApi
internal class StreamLane(
    val core: Http2Core,
    val start: Start,
    withBody: Boolean,
) : ResponseEvents<ReceivedHead>,
    MessageContent,
    StreamEnder {
    val pipe = TunnelPipe(core.pipes.factory, core.clock, H2_FRAME_BYTES)
    private val built: Built get() = start.built

    /** What the lane gave the request: a stream, or why not. Completed once. */
    val opened = CompletableDeferred<OpenResult>()
    private val head = CompletableDeferred<HeadResult>()
    private val place = AtomicReference<Place>(Place.Waiting)
    private val halves = AtomicReference<Halves>(if (withBody) Halves.Open else Halves.RequestDone)
    private val reset = AtomicReference<ResetAsk>(ResetAsk.None)
    private val interim = AtomicReference(InterimHeads.Ignore)
    private val taken = AtomicReference<Taken>(Taken.Not)
    private val released = AtomicReference<Released>(Released.Live)

    // Each copy of memory the lane made is freed once, by whichever of the caller's release and the lane's arrival comes second: one word
    // holds which of the three were taken (a word per copy was 32 B more on every exchange).
    private val freed = AtomicInt(0)

    private fun firstToFree(part: Int): Boolean {
        while (true) {
            val seen = freed.load()
            if (seen and part != 0) return false
            if (freed.compareAndSet(seen, seen or part)) return true
        }
    }

    private val trailers = AtomicReference<Trailers>(Trailers.NotReached)
    private val pendingTrailers = AtomicReference<Fields>(Fields.Empty)
    private val trailersTaken = CompletableDeferred<Outcome<Unit>>()

    /** What the lane runs the request's content from: this stream's writes, or none (HEADERS carries END_STREAM). */
    val content: MessageContent = if (withBody) this else MessageContent.None

    /** The stream's id, set on the lane before [opened] completes. */
    var id: H2Stream = H2Stream(0)

    // Lane only: the lent segments the connection had no room for (their handle), offered again at the next flush.
    private var held = TunnelPipe.NONE
    private var finished = false

    init {
        core.pipes.streamOpened()
        pipe.wakeWith(core.session.laneWake)
        pipe.endWith(this)
    }

    // ── a caller waiting for a stream ────────────────────────────────────────────────────────────────────────────────

    /** The lane opened a stream for this request: false when its caller gave up first. */
    fun claim(): Boolean = place.compareAndSet(Place.Waiting, Place.Taken)

    fun isAbandoned(): Boolean = place.load() === Place.Abandoned

    /** The caller gives up waiting for a stream: true when none was opened for it, false when the lane already took it. */
    fun abandon(): Boolean = place.compareAndSet(Place.Waiting, Place.Abandoned)

    fun refuse(why: Failure) {
        // Over before its caller hears why: a stream that never was is not reset by whoever releases it.
        halves.store(Halves.Over)
        freeBuilt()
        opened.complete(OpenResult.Refused(why))
        head.complete(HeadResult.Failed(why))
    }

    // ── the callers' side ────────────────────────────────────────────────────────────────────────────────────────────

    suspend fun response(told: InterimHeads): Outcome<Http2Response> {
        interim.store(told)
        // The option is read twice and held in no local: a local would be kept in this suspension's state (8 bytes a spilled duration).
        val got =
            if (core.options.readPolicy is Deadline.Within) {
                core.clock.within(core.options.readPolicy as Deadline.Within, { HeadResult.Failed(DeadlinePassed(0)) }) { head.await() }
            } else {
                head.await()
            }
        return answered(got)
    }

    /** The final head of the answer to a tunnel, waited for at most [wait] in all: the opener's own, whatever the read policy is. */
    suspend fun answer(wait: Deadline): Outcome<Http2Response> =
        answered(core.clock.within(wait.toDuration(), { HeadResult.Failed(DeadlinePassed(0)) }) { head.await() })

    private fun answered(got: HeadResult): Outcome<Http2Response> =
        when (got) {
            is HeadResult.Arrived -> Outcome.ok(responseOf(got.head))
            is HeadResult.Failed -> Outcome.failed(got.failure)
        }

    private fun responseOf(head: ResponseHead): Http2Response {
        while (true) {
            val now = taken.load()
            if (now is Taken.Is) return now.response
            val made = Http2Response(this, head)
            if (taken.compareAndSet(now, Taken.Is(made))) return made
        }
    }

    /** [Trailers.NotReached] until a read of the body returned its end, then what the lane saw. */
    fun trailers(): Trailers = if (pipe.endRead() is PieceInbox.Peer.Over) trailers.load() else Trailers.NotReached

    val reads: ScopedReads get() = pipe.reads
    val sends: ScopedSends get() = pipe.sends

    /** The caller's reset: RST_STREAM ends BOTH directions (RFC 9113 sections 5.1 and 6.4), so our reads end [End.WeReset] too. */
    fun resetBoth(code: H2Code) {
        askReset(code)
        pipe.readsEnded(End.WeReset(code))
    }

    private fun askReset(code: H2Code) {
        reset.compareAndSet(ResetAsk.None, ResetAsk.Asked(code))
        pipe.endWrites(End.WeReset(code))
        pipe.wake()
    }

    fun resetAsked(): ResetAsk = reset.load()

    /** The stream is over on both halves, as the lane saw them. */
    fun isOver(): Boolean = halves.load() === Halves.Over

    /**
     * The caller is done with this stream (its response closed, or its scope ended): what is unread is closed, a stream still running
     * is reset with CANCEL (RFC 9113 section 8.1), and the head's and trailers' memory goes back. Safe to call twice.
     */
    fun release() {
        if (!released.compareAndSet(Released.Live, Released.Done)) return
        pipe.leave()
        if (!isOver()) askReset(H2Code.Cancel)
        // After the reset: it lets go of the write in flight, whose run goes back to the connection's pool, and the pool is emptied last.
        core.pipes.streamClosed()
        freeHead()
        freeTrailers()
    }

    // A copy the lane made after the caller's release is freed by the lane, as it arrives: release's sweep had already passed.
    private fun freeHead() {
        if (!head.isCompleted) return
        val got = head.getCompleted()
        if (got is HeadResult.Arrived && firstToFree(FREED_HEAD)) {
            got.head.fields.let { if (it is FieldList) it.release() }
        }
    }

    private fun freeTrailers() {
        val kept = trailers.load()
        if (kept is Trailers.Received && firstToFree(FREED_TRAILERS)) {
            kept.fields.let { if (it is FieldList) it.release() }
        }
    }

    private fun freeBuilt() {
        if (firstToFree(FREED_BUILT)) built.release()
    }

    /**
     * The stream left the connection with its request content not finished (the peer reset it after answering whole, the connection ended,
     * a reset of ours was written, a piece passed the length): what the writer lent is closed, so the write waiting on it goes, and its
     * writes fail with [end]. The stream is over on both halves.
     */
    override fun gone(end: End) {
        pipe.endWrites(end)
        dropHeld()
        // Over before the writer of trailers hears it: a stream that left the connection is not reset by whoever releases it.
        halves.store(Halves.Over)
        trailersTaken.complete(Outcome.failed(end))
    }

    /** A tunnel's goodbye: the peer's end within [bound], or the stream reset with CANCEL and the reads ended `Lost(EndUnconfirmed)`; then released. */
    suspend fun goodbye(bound: Duration): Goodbye {
        val answer =
            if (pipe.awaitReadsOver(bound)) {
                Goodbye.PeerEnded
            } else {
                // The reads end first: once the reset is asked the lane may end them with the reset itself.
                pipe.readsEnded(End.Lost(LossKind.EndUnconfirmed))
                askReset(H2Code.Cancel)
                Goodbye.Unanswered
            }
        release()
        return answer
    }

    /** `closeWrite(trailers)`: the fields are lent to the lane, which answers when it wrote them. */
    suspend fun closeWrite(fields: Fields): Outcome<Unit> {
        for (i in 0 until fields.size) {
            val name = fields.name(i)
            if (name.text.startsWith(':') || FieldRules.isConnectionSpecificName(name)) return Outcome.failed(FieldNotAllowed(name))
        }
        if (fields.size == 0) return pipe.closeWrite()
        pendingTrailers.store(fields)
        return pipe.closeWrite().fold({ trailersTaken.await() }, { Outcome.failed(it) })
    }

    // ── the stream's ends, for the pipe: a write that cannot be taken back resets the stream ───────────────────────

    override fun closed() = Unit

    override fun aborted() = askReset(H2Code.Cancel)

    // ── the stream's response, on the lane ───────────────────────────────────────────────────────────────────────────

    override fun head(response: ReceivedHead) {
        if (response.status.code < FINAL_STATUS) {
            try {
                interim.load().interim(response)
            } catch (_: Throwable) {
                // A caller's callback that threw ends this stream, not the connection.
                askReset(H2Code.InternalError)
            }
            return
        }
        head.complete(HeadResult.Arrived(response.toHead(core.memory)))
        // An error status stops a request's content (the connection's machine stops framing it too; a tunnel's refusal is let go of by its caller): what the writer still holds goes back,
        // and its next write ends with this side's reset, no error (RFC 9113 §8.1). The response is read on.
        if (start is Start.Plain && stopsRequestContent(response.status.code) && halves.load() === Halves.Open) {
            dropHeld()
            requestEnded()
            pipe.endWrites(End.WeReset(H2Code.NoError))
        }
        if (released.load() === Released.Done) freeHead()
    }

    override fun piece(content: ByteSegments) = pipe.deliver(content)

    override fun ended(
        end: End,
        trailers: Fields,
    ) {
        if (!head.isCompleted) {
            head.complete(HeadResult.Failed(refusalOf(end)))
        } else if (end === End.PeerFinished) {
            this.trailers.store(if (trailers.size == 0) Trailers.None else Trailers.Received(copyOf(trailers)))
            if (released.load() === Released.Done) freeTrailers()
        }
        freeBuilt()
        responseEnded()
        // A response that ended whole leaves our direction open (the upload may go on, and its trailers with it); any other end ends it, then
        // what was held goes.
        if (end !== End.PeerFinished) trailersTaken.complete(Outcome.failed(end))
        pipe.readsEnded(end)
        if (end !== End.PeerFinished) dropHeld()
    }

    private fun copyOf(fields: Fields): FieldList {
        val list = FieldList(core.memory)
        for (i in 0 until fields.size) list.addBinary(fields.name(i), fields.value(i))
        return list
    }

    private fun refusalOf(end: End): Failure = if (end is End.PeerReset && end.code == H2Code.RefusedStream) NotProcessed(end.code) else end

    private fun responseEnded() {
        while (true) {
            val now = halves.load()
            val next =
                when (now) {
                    Halves.Open -> Halves.ResponseDone
                    Halves.RequestDone -> Halves.Over
                    else -> return
                }
            if (halves.compareAndSet(now, next)) return
        }
    }

    private fun requestEnded() {
        while (true) {
            val now = halves.load()
            val next =
                when (now) {
                    Halves.Open -> Halves.RequestDone
                    Halves.ResponseDone -> Halves.Over
                    else -> return
                }
            if (halves.compareAndSet(now, next)) return
        }
    }

    // What the connection never took is the writer's again: closed, which lets the writer go.
    private fun dropHeld() {
        if (held > TunnelPipe.NONE) byteSegmentsOf(held).close()
        held = TunnelPipe.NONE
    }

    // ── the stream's request content, on the lane ────────────────────────────────────────────────────────────────────

    override fun writeTo(out: ContentOutlet) {
        try {
            offer(out)
        } catch (_: ContentLengthMismatch) {
            // The content is not the length its head declared: the stream ends, and the writer's write fails with our reset. The reset is
            // asked first, so the writer let go of its piece finds our direction ended.
            askReset(H2Code.InternalError)
            dropHeld()
        }
    }

    private fun offer(out: ContentOutlet) {
        while (!finished) {
            val step = if (held != TunnelPipe.NONE) held else pipe.takeOutbound()
            held = TunnelPipe.NONE
            when (step) {
                TunnelPipe.NONE -> return
                TunnelPipe.FINISH ->
                    if (out.finish(pendingTrailers.load()) == Put.Full) {
                        held = step
                        return
                    } else {
                        finished = true
                        requestEnded()
                        trailersTaken.complete(Outcome.Ok)
                    }
                // The caller's own bytes, framed where they lie: the connection lets go of them once the windows took them.
                else ->
                    // What the lane took from the writer is the lane's until then: a throw out of the outlet leaves it in [held]. It is stored
                    // only when it stays, because storing every piece costs an object a write.
                    try {
                        if (out.piece(byteSegmentsOf(step)) == Put.Full) {
                            held = step
                            return
                        }
                    } catch (e: ContentLengthMismatch) {
                        held = step
                        throw e
                    }
            }
        }
    }

    companion object {
        /** RFC 9113 section 4.2: no peer asks for less than this, so a piece of this size is never split by a frame. */
        const val H2_FRAME_BYTES = 16384
        private const val FINAL_STATUS = 200
        private const val FREED_BUILT = 1
        private const val FREED_HEAD = 2
        private const val FREED_TRAILERS = 4
    }
}

private fun Built.release() {
    if (this is Built.Hosted) fields.release()
}

/** The handle of a request with no content. */
@ExperimentalHttpApi
@ExperimentalIoApi
internal open class CallHandle(
    internal val lane: StreamLane,
) : Http2Call {
    override val stream: H2Stream get() = lane.id

    override suspend fun response(interim: InterimHeads): Outcome<Http2Response> = lane.response(interim)

    override fun reset(code: H2StreamCode): Unit = lane.resetBoth(code.code)
}

/** The handle of a tunnel: an exchange that can say goodbye. */
@ExperimentalHttpApi
@ExperimentalIoApi
internal class TunnelHandle(
    lane: StreamLane,
) : CallHandle(lane),
    Http2Tunnel {
    override val body: Http2RequestBody = RequestBodyHandle(lane)

    override suspend fun goodbye(bound: Duration): Goodbye = lane.goodbye(bound)

    /** The server's answer, waited for at most [wait] in all. */
    suspend fun answer(wait: Deadline): Outcome<Http2Response> = lane.answer(wait)

    override fun close(): Unit = lane.release()
}

/** The handle of a request with content. */
@ExperimentalHttpApi
@ExperimentalIoApi
internal class ExchangeHandle(
    lane: StreamLane,
) : CallHandle(lane),
    Http2Exchange {
    override val body: Http2RequestBody = RequestBodyHandle(lane)
}

@ExperimentalHttpApi
@ExperimentalIoApi
private class RequestBodyHandle(
    private val lane: StreamLane,
) : Http2RequestBody {
    override val writePolicy: Deadline get() = lane.core.options.writePolicy

    @com.ditchoom.io.InternalIoApi
    override val scopedSends: ScopedSends get() = lane.sends

    override suspend fun closeWrite(): Outcome<Unit> = lane.pipe.closeWrite()

    override suspend fun closeWrite(trailers: Fields): Outcome<Unit> = lane.closeWrite(trailers)
}

@ExperimentalHttpApi
@ExperimentalIoApi
private class ResponseBodyHandle(
    private val lane: StreamLane,
) : Http2ResponseBody {
    override val readPolicy: Deadline get() = lane.core.options.readPolicy

    @com.ditchoom.io.InternalIoApi
    override val scopedReads: ScopedReads get() = lane.reads
}

/**
 * The response of an [Http2Call], a handle: [close] releases it. A body not read to its end is reset with CANCEL on close (RFC 9113
 * section 8.1).
 */
@ExperimentalHttpApi
@ExperimentalIoApi
public class Http2Response internal constructor(
    private val lane: StreamLane,
    /** The final head (status and fields), a copy in memory from the connection's factory, valid until [close]. */
    public val head: ResponseHead,
) : AutoCloseable {
    /** The response content: every [com.ditchoom.io.ByteIn] verb, read in place, the piece's flow-control credit returned as it is released, or when it is kept (`retain()`). */
    public val body: Http2ResponseBody = ResponseBodyHandle(lane)

    /**
     * The trailing field section: [Trailers.NotReached] until [body] was read to its end, then [Trailers.Received] (valid until
     * [close]) when a trailing HEADERS ended it and [Trailers.None] when the last DATA did.
     */
    public fun trailers(): Trailers = lane.trailers()

    override fun close(): Unit = lane.release()

    override fun toString(): String = "Http2Response(${lane.id})"
}
