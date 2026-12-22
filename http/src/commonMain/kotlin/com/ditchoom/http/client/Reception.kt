@file:OptIn(com.ditchoom.buffer.InternalBufferApi::class)

package com.ditchoom.http.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.byteSegmentsOf
import com.ditchoom.buffer.pool.handleOf
import com.ditchoom.buffer.pool.runCountOf
import com.ditchoom.http.BodyBound
import com.ditchoom.http.BodySent
import com.ditchoom.http.ContentLengthMismatch
import com.ditchoom.http.ContentOutlet
import com.ditchoom.http.FieldList
import com.ditchoom.http.FieldNames
import com.ditchoom.http.HeadOctets
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.Method
import com.ditchoom.http.ReceivedHead
import com.ditchoom.http.Redirects
import com.ditchoom.http.RequestHead
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.RequestUnfinished
import com.ditchoom.http.RetryHint
import com.ditchoom.http.Status
import com.ditchoom.http.StatusClass
import com.ditchoom.http.h2.H2Code
import com.ditchoom.http.nameIs
import com.ditchoom.http.retryAfter
import com.ditchoom.http.stopsRequestContent
import com.ditchoom.http.valueBytes
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.Put
import com.ditchoom.sansio.Seq
import com.ditchoom.sansio.ownedCopy
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CompletionHandler
import kotlinx.coroutines.flow.FlowCollector
import kotlin.concurrent.atomics.AtomicReference
import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.resume

/** Who a connection's lane answers: an attempt's [Reception], or nobody. */
internal sealed interface Receiver {
    object Nobody : Receiver
}

/**
 * One attempt of a call as its connection's lane sees it: the request it sends, the response as it arrives, and the
 * caller who waits. Every call from the lane carries the [Turn] it is for, and one that is late (the attempt is over,
 * whatever came after) is refused and counted ([Pool.refusedLate]) before it touches anything.
 *
 * Reused for the next attempt only when the lane finished with it and its caller stayed ([isReusable]). An attempt its
 * caller left keeps its reception for good: the lane may still be inside it, and can reach no other attempt through it.
 */
internal class Reception(
    private val pool: PoolState,
    private val buffers: BufferFactory,
    private val maxContent: Long,
) : Receiver {
    private val handover = Handover()

    /** A streamed call's content, on its way to the caller. */
    val stream = BodyStream()

    /** [Unasked] until the caller waits, then the caller, then [Answered]: whoever takes the caller out resumes it. */
    private val waiter = AtomicReference<Continuation<Unit>>(Unasked)

    // ── the attempt: written by the caller before the lane can see it ────────────────────────────────────────────

    private var turn = Turn(0)
    private var placement: Placement = NotPlaced
    private var lease = 0L
    private var seq = Seq(0)
    private var call = 0L
    private var handler: FlowCollector<ReadBuffer> = NoHandler
    private var onLane: PieceHandler = NoPieceHandler
    private var content: ReadBuffer = ReadBuffer.EMPTY_BUFFER
    private var contentFrom = 0

    var head: RequestHead = NoHead
        private set

    var hasContent = 0
        private set

    /** Which answers keep their head's fields: a failure's always, a success's when the call asked. */
    private var wanted: HeadWanted = HeadWanted.OnFailure

    /** The fields of the answer's head, in managed memory, when [wanted] says to keep them. */
    private var kept: HeadKept = HeadKept.None

    private val again = HeadKept.Octets(HeadOctets(buffers))

    /** What [head] kept of the last answer's fields; valid until the next [begin]. */
    fun keptHead(): HeadKept = kept

    /** The writer's side of a streamed request's content; [Streaming.Not] for content sent whole, or none. */
    private var outflow: Streaming = Streaming.Not

    /** Where a call read by a block gets its content; [Lending.Not] for any other. */
    private var lending: Lending = Lending.Not

    private var tracking: CallTracking = CallTracking.Off

    /** Whether a redirect status is the call's answer, or only leads to it. */
    private var redirects: Redirects = Redirects.Off

    /** The next attempts are of a call with these: how its content streams, who reads its answer, who follows it. */
    fun serve(
        outflow: Streaming,
        tracking: CallTracking,
        redirects: Redirects,
    ) {
        this.outflow = outflow
        this.tracking = tracking
        this.redirects = redirects
    }

    /** The next attempt's 2xx content goes to [to]. */
    fun lendTo(to: Lending) {
        lending = to
    }

    // ── written by the lane, read by the caller once resumed ─────────────────────────────────────────────────────

    /**
     * What the pool's end left of this attempt, in [RequestUnfinished]'s words, when the end cut it before any response head came:
     * written on the lane, read once the connection's pump is over. Null when nothing is owed.
     */
    var owes = false
        private set
    private var owedHead = false
    private var owedContent = 0L

    /** What [owes] says is owed, in [RequestUnfinished]'s words. Only when [owes]. */
    fun owedRequest(): RequestUnfinished =
        if (owedHead) RequestUnfinished.SentNoAck(call, BodySent.Counted(owedContent.bytes)) else RequestUnfinished.NotSent(call)

    /** How far the attempt came: [O_NONE], [O_NOT_PROCESSED], [O_ENDED] or [O_ANSWERED]. */
    var outcome = O_NONE
        private set
    var end: Failure = End.WeFinished
        private set
    var status = 0
        private set
    var keepAlive = Pool.NO_KEEP_ALIVE
        private set
    var hint: RetryHint = RetryHint.Unstated
        private set
    var received = 0L
        private set

    /** The version the answer came in. */
    var version: HttpVersion = HttpVersion.Http11
        private set

    /** Whether any byte of a response came: of an interim head, or of half a head, too. */
    var heard = false
        private set

    /** Request content bytes the connection took of this attempt. */
    var contentTaken = 0L
        private set

    /** Why the request's content could not be sent as its head declares it; [ContentFault.None] while it can. */
    var contentFault: ContentFault = ContentFault.None
        private set
    var tooLarge = 0
        private set

    /**
     * [ON_CALLER] once a streamed call's 2xx head arrived: its pieces go to [stream] and its caller was resumed.
     * [ON_LANE] for one handled on the lane: its pieces go to its handler, and its caller is resumed when it ends.
     */
    var streaming = 0
        private set

    /** What the handler on the lane did: [LaneHandled.Threw] once it threw. */
    var laneHandled: LaneHandled = LaneHandled.Clean
        private set
    private var offered = OFFER_NONE
    private var pieces = 0

    // The one piece of a content in one piece, held by its raw handle while [holding]: the caller reads it in place.
    private var held = 0L
    private var holding = false
    private var assembled: PlatformBuffer = buffers.allocate(0.bytes)

    private val cancelled: CompletionHandler = { leave() }

    // ── the caller ───────────────────────────────────────────────────────────────────────────────────────────────

    /** Whether the next attempt may use it: the lane is done with the last one, and nobody left it. */
    val isReusable: Boolean get() = handover.isDone && turn.number < BodyStream.LAST_TURN

    /** Whether the attempt's handler had pieces, or may have. */
    val mayHaveHandled: Boolean get() = handover.hasStreamed(turn)

    /** The request of the next attempts: [head], and its content, which no other reception reads. */
    fun carry(
        head: RequestHead,
        content: ReadBuffer,
        hasContent: Int,
        wanted: HeadWanted = HeadWanted.OnFailure,
    ) {
        this.wanted = wanted
        this.head = head
        this.content = content
        contentFrom = content.position()
        this.hasContent = hasContent
    }

    /** The next attempt of call number [call], on a connection lent under [lease], its response to [handler] ([onLane] for one on the lane). */
    fun begin(
        call: Long,
        lease: Long,
        handler: FlowCollector<ReadBuffer>,
        onLane: PieceHandler,
    ): Turn {
        releaseContent()
        this.call = call
        owes = false
        placement = NotPlaced
        this.lease = lease
        this.handler = handler
        this.onLane = onLane
        if (hasContent != 0) content.position(contentFrom)
        outcome = O_NONE
        kept = HeadKept.None
        end = End.WeFinished
        offered = OFFER_NONE
        status = 0
        keepAlive = Pool.NO_KEEP_ALIVE
        hint = RetryHint.Unstated
        received = 0
        contentTaken = 0
        heard = false
        contentFault = ContentFault.None
        tooLarge = 0
        streaming = 0
        laneHandled = LaneHandled.Clean
        waiter.store(Unasked)
        turn = handover.begin()
        if (handler !== NoHandler && handler !== OnLane && handler !== Lent) stream.begin(turn)
        return turn
    }

    /** The connection took the attempt: [placement] reaches it, in its place [seq]. */
    fun placed(
        placement: Placement,
        seq: Seq,
    ) {
        this.placement = placement
        this.seq = seq
        val flow = outflow
        if (flow is Streaming.From) flow.outflow.carriedBy(placement, lease)
    }

    /** The connection has no place for it any more: nothing was sent. */
    fun notPlaced() {
        outcome = O_NOT_PROCESSED
        handover.finish(turn).let { }
    }

    /** Waits for the attempt: [cont] is resumed by the lane, or here when it ended before anyone waited. */
    fun submit(cont: CancellableContinuation<Unit>) {
        if (!waiter.compareAndSet(Unasked, cont)) return cont.resume(Unit)
        cont.invokeOnCancellation(cancelled)
        // One that is gone is told its end, or was left by this caller.
        placement.submit(seq)
    }

    /**
     * The caller leaves the attempt: its place is abandoned and its connection ended. Any thread, however often: a
     * reception left is never reused, so this names the same attempt whenever it runs.
     */
    fun leave() {
        val takes = handover.leave(turn)
        placement.left(seq, lease)
        // Released here only once the lane handed it over; before that, the lane releases it.
        if (takes) releaseHeld()
    }

    /** Ends the attempt's connection, or its stream, though its caller stayed to the end: what was left of its content is not wanted any more. */
    fun cut() = placement.cut(lease)

    /** The content received whole, [received] bytes: valid until [releaseContent]. */
    fun contentView(): ReadBuffer =
        when (pieces) {
            0 -> ReadBuffer.EMPTY_BUFFER
            1 -> if (holding) byteSegmentsOf(held).onlyRun() else assembledView()
            else -> assembledView()
        }

    private fun assembledView(): ReadBuffer {
        assembled.position(0)
        assembled.setLimit(received.toInt())
        return assembled
    }

    /** Releases the content: by whoever the hand-over made it the content of. */
    fun releaseContent() {
        releaseHeld()
        pieces = 0
        if (assembled.capacity > 0) {
            assembled.position(0)
            assembled.setLimit(assembled.capacity)
        }
    }

    /** Between calls: nothing of the last one's is kept alive. Only when [isReusable]. */
    fun rest() {
        placement = NotPlaced
        handler = NoHandler
        outflow = Streaming.Not
        lending = Lending.Not
        tracking = CallTracking.Off
        redirects = Redirects.Off
        onLane = NoPieceHandler
        content = ReadBuffer.EMPTY_BUFFER
    }

    // ── the lane ─────────────────────────────────────────────────────────────────────────────────────────────────

    /** A response head of [turn]. */
    fun head(
        turn: Turn,
        response: ReceivedHead,
    ) {
        if (!admits(turn)) return
        heard = true
        val code = response.status.code
        if (code < 200) return
        status = code
        version = response.version
        if (tracking !== CallTracking.Off && isAnswer(code)) declaredLength(response.fields) { tracking.downloads(it) }
        val flow = outflow
        // The server said no: its writer's next write fails, and the answer is read on (RFC 9112 section 9.5, RFC 9113 section 8.1).
        if (flow is Streaming.From && stopsRequestContent(code)) flow.outflow.over(End.WeReset(noError()))
        if (wanted === HeadWanted.Always || Status(code).statusClass != StatusClass.Successful) {
            kept = HeadKept.Of(copied(response.fields))
        } else if (wanted === HeadWanted.IfCut) {
            // Kept as octets in this reception's own memory: only a content cut short, or a block, makes fields of them.
            again.octets.keep(response.fields)
            kept = again
        }
        keepAlive = keepAliveTimeout(response.fields)
        if (response.status.asksLater) hint = response.fields.retryAfter()
        if (handler === NoHandler || Status(code).statusClass != StatusClass.Successful) return
        // A caller that left before its head streams nothing: its pieces are released as they come.
        if (!handover.stream(turn)) return
        if (handler === OnLane) {
            // The pieces go to the handler here, as they come; the caller is resumed when the content ends.
            streaming = ON_LANE
            return
        }
        // A streamed 2xx: the caller takes the content from here, as it comes.
        val to = lending
        if (handler === Lent && to is Lending.To) declaredLength(response.fields) { to.content.expects(it) }
        streaming = if (handler === Lent) LENT else ON_CALLER
        waiter.exchange(Answered).resume(Unit)
    }

    /** A piece of [turn]'s content. */
    fun piece(
        turn: Turn,
        content: ByteSegments,
    ) {
        if (!admits(turn)) return content.close()
        val n = content.size.inWholeBytes.toInt()
        if (isAnswer(status)) tracking.received(n.toLong())
        if (streaming == ON_LANE) return handle(turn, content, n)
        if (streaming == LENT) {
            received += n
            val to = lending
            return if (to is Lending.To) to.content.deliver(content) else content.close()
        }
        if (streaming == ON_CALLER) {
            received += n
            if (stream.offer(turn, content) == Admission.Late) pool.refuseLate()
            return
        }
        if (tooLarge != 0) return content.close()
        if (!isAnswer(status) && received + n > REDIRECT_BOUND) {
            // The text of a redirect that is followed: more of it is not worth reading to keep the connection.
            tooLarge = 1
            content.close()
            return placement.cut(lease)
        }
        if (received + n > maxContent) {
            tooLarge = 1
            // The start of an error body is still its evidence; a success too large is no answer at all.
            if (Status(status).statusClass == StatusClass.Successful) releaseHeld()
            return content.close()
        }
        received += n
        when (pieces) {
            0 -> {
                pool.pause(Pool.BEFORE_HOLD)
                if (content.runCountOf() == 1) {
                    held = handleOf(content)
                    holding = true
                } else {
                    ensureAssembled(received.toInt())
                    content.forEachRun { assembled.write(it) }
                    content.close()
                }
            }
            else -> {
                ensureAssembled(received.toInt())
                if (holding) {
                    assembled.write(byteSegmentsOf(held).onlyRun())
                    releaseHeld()
                }
                content.forEachRun { assembled.write(it) }
                content.close()
            }
        }
        pieces++
        // It left as the piece was stored: the lane releases what it holds.
        if (handover.admit(turn) == Admission.Left) releaseContent()
    }

    /** A piece of a call handled on the lane, to its handler; once it threw (or the caller left), released unread. */
    private fun handle(
        turn: Turn,
        content: ByteSegments,
        n: Int,
    ) {
        received += n
        if (laneHandled !== LaneHandled.Clean) return content.close()
        try {
            content.forEachRun { onLane.piece(it) }
        } catch (e: Throwable) {
            laneHandled = LaneHandled.Threw(e)
            // The caller rethrows it now and ends the connection; the rest of the content is released as it comes.
            waiter.exchange(Answered).resume(Unit)
        } finally {
            content.close()
        }
    }

    /** What is ready of [turn]'s request content. */
    fun writeContent(
        turn: Turn,
        out: ContentOutlet,
    ) {
        if (!admits(turn)) return
        val flow = outflow
        if (flow is Streaming.From) return stream(flow.outflow, out)
        if (offered == OFFER_NONE) {
            // The caller's content is borrowed and the connection may still hold the piece after the call returns (a
            // response can come before the request content has left): it goes as an owned copy in this line's memory.
            val owned = buffers.ownedCopy(content)
            if (out.piece(owned) != Put.Taken) {
                owned.close()
                return
            }
            offered = OFFER_PIECE
            took(content.remaining().toLong())
        }
        if (offered == OFFER_PIECE && out.finish(Fields.Empty) == Put.Taken) offered = OFFER_DONE
    }

    private fun took(bytes: Long) {
        contentTaken += bytes
        tracking.sent(bytes)
    }

    /** What the writer of a streamed request lent; content that is not the length its head declares ends the attempt. */
    private fun stream(
        flow: Outflow,
        out: ContentOutlet,
    ) {
        try {
            flow.writeTo(out, ::took)
        } catch (e: ContentLengthMismatch) {
            contentFault = ContentFault.Is(lengthFailure(e))
            flow.over(End.WeReset(EndCode.None))
            placement.cut(lease)
        }
    }

    /** The trailing fields of [turn]'s response, before its end. */
    fun trailers(
        turn: Turn,
        trailers: Fields,
    ) {
        val to = lending
        if (streaming == LENT && to is Lending.To && handover.admit(turn) == Admission.Open) to.content.trailers(trailers)
    }

    /** "No error" as the answer's version says it: HTTP/1.1 has no code to say it with. */
    private fun noError(): EndCode = if (version == HttpVersion.Http2) H2Code.NoError else EndCode.None

    private fun isAnswer(code: Int): Boolean = redirects === Redirects.Off || !leadsOn(code)

    /**
     * The pool is ending and [turn]'s attempt was cut by that before any head came: it owes the server [headSent] and
     * [contentSent] bytes, as [RequestUnfinished.NotSent] or [RequestUnfinished.SentNoAck]. An attempt its caller left is not the end's.
     */
    fun cutByEnd(
        turn: Turn,
        headSent: Boolean,
        contentSent: Long,
    ) {
        if (!pool.isClosed || !admits(turn) || status != 0) return
        owes = true
        owedHead = headSent
        owedContent = contentSent
    }

    /** Some of a response to [turn] came that was never a head. */
    fun heardSomething(turn: Turn) {
        if (admits(turn)) heard = true
    }

    /** How [turn] came out, before [finish] hands it over. */
    fun settle(
        turn: Turn,
        outcome: Int,
        end: Failure,
    ) {
        if (!admits(turn)) return
        this.outcome = outcome
        this.end = end
        if (outcome == O_NOT_PROCESSED || end !is End) return
        val flow = outflow
        // A whole answer to a request still being written: the server takes no more of it, and no write failed.
        if (flow is Streaming.From) flow.outflow.over(if (end === End.PeerFinished) End.PeerReset(noError()) else end)
        if (status != 0 && isAnswer(status)) tracking.over(end)
    }

    /**
     * The lane is done with [turn]: the caller to resume, last, or [Answered] when it left or was resumed. Its content is
     * the caller's from here, or, when it left, released now.
     */
    fun finish(turn: Turn): Continuation<Unit> {
        when (handover.finish(turn)) {
            Admission.Open -> return waiter.exchange(Answered)
            Admission.Left -> {
                releaseContent()
                // What the connection held of the writer's bytes goes back: a writer cancelled in a write waits for that.
                val flow = outflow
                if (flow is Streaming.From) flow.outflow.over(End.WeReset(EndCode.None))
            }
            Admission.Late -> pool.refuseLate()
        }
        return Answered
    }

    /** [turn]'s stream is over with [end]. After [finish], last: once it ends, its caller may return. */
    fun endStream(
        turn: Turn,
        end: End,
    ) {
        if (stream.end(turn, end) == Admission.Late) pool.refuseLate()
    }

    /** As [endStream], for whichever stream the attempt had when it ended: [streaming], read before [finish] let its caller go. */
    fun endStreaming(
        turn: Turn,
        streaming: Int,
        end: End,
    ) {
        if (streaming == ON_CALLER) return endStream(turn, end)
        val to = lending
        if (streaming == LENT && to is Lending.To) to.content.ended(end)
    }

    private fun admits(turn: Turn): Boolean {
        val found = handover.admit(turn)
        if (found == Admission.Late) pool.refuseLate()
        return found == Admission.Open
    }

    private fun releaseHeld() {
        if (holding) {
            holding = false
            byteSegmentsOf(held).close()
        }
    }

    private fun ensureAssembled(size: Int) {
        val a = assembled
        if (a.capacity >= size) return
        val grown = buffers.allocate((maxOf(size, a.capacity * 2, MIN_ASSEMBLED)).bytes)
        if (a.capacity > 0) {
            a.setLimit(a.position())
            a.position(0)
            grown.write(a)
        }
        assembled = grown
    }

    override fun toString(): String = "Reception($turn, outcome=$outcome, status=$status)"

    companion object {
        const val O_NONE = 0
        const val O_NOT_PROCESSED = 1
        const val O_ENDED = 2
        const val O_ANSWERED = 3

        /** [streaming]: a streamed 2xx whose pieces go to the caller, or to the handler on the lane. */
        const val ON_CALLER = 1
        const val ON_LANE = 2

        /** [streaming]: a 2xx whose content is lent to its caller's block. */
        const val LENT = 3

        /** The most content of a followed redirect that is read, so that its connection can be used again. */
        private const val REDIRECT_BOUND = 16_384L

        private const val OFFER_NONE = 0
        private const val OFFER_PIECE = 1
        private const val OFFER_DONE = 2
        private const val MIN_ASSEMBLED = 4096
    }
}

/** No request yet. */
internal val NoHead = RequestHead(Method.Get, RequestTarget.Root, HttpVersion.Http11, Fields.Empty)

/** Nobody waits for the attempt yet. */
internal object Unasked : Continuation<Unit> {
    override val context: CoroutineContext get() = EmptyCoroutineContext

    override fun resumeWith(result: Result<Unit>) = Unit
}

/** Whoever waited for the attempt was resumed, or is about to be. */
internal object Answered : Continuation<Unit> {
    override val context: CoroutineContext get() = EmptyCoroutineContext

    override fun resumeWith(result: Result<Unit>) = Unit
}

/** No handler: a decoded call. */
internal object NoHandler : FlowCollector<ReadBuffer> {
    override suspend fun emit(value: ReadBuffer) = Unit
}

/** A call handled on the lane: the mark it carries as its handler. */
internal object OnLane : FlowCollector<ReadBuffer> {
    override suspend fun emit(value: ReadBuffer) = Unit
}

/** A call whose 2xx is read by its caller's block: the mark it carries as its handler. */
internal object Lent : FlowCollector<ReadBuffer> {
    override suspend fun emit(value: ReadBuffer) = Unit
}

/** Whether a request's content is written while the call runs. */
internal sealed interface Streaming {
    object Not : Streaming

    class From(
        val outflow: Outflow,
    ) : Streaming
}

/** Whether a response's content is lent to a block. */
internal sealed interface Lending {
    object Not : Lending

    class To(
        val content: LentContent,
    ) : Lending
}

/** Whether a request's content fit what its head declared. */
internal sealed interface ContentFault {
    object None : ContentFault

    class Is(
        val why: Failure,
    ) : ContentFault
}

/** Whether a client that follows redirects goes on from an answer of [code] (RFC 9110 section 15.4). */
internal fun leadsOn(code: Int): Boolean = code == 301 || code == 302 || code == 303 || code == 307 || code == 308

/** The length [fields] declare, when they declare one. */
private inline fun declaredLength(
    fields: Fields,
    known: (ByteCount) -> Unit,
) {
    var bound = BodyBound.None
    for (i in 0 until fields.size) {
        if (fields.nameIs(i, FieldNames.ContentLength)) bound = fields.valueBytes(i) { b, from, to -> bound.declare(b, from, to) }
    }
    bound.fold(none = { }, exactly = { known(it.bytes) }, invalid = { })
}

/** No handler on the lane. */
internal object NoPieceHandler : PieceHandler {
    override fun piece(bytes: ReadBuffer) = Unit
}

/** What a handler on the lane did with a call's pieces. */
internal sealed interface LaneHandled {
    /** Took every piece it was given. */
    object Clean : LaneHandled

    /** Threw [error]: the caller rethrows it. */
    class Threw(
        val error: Throwable,
    ) : LaneHandled
}

/** Which answers keep the fields of their head: a failure's always; a success's only when the call asked. */
internal sealed interface HeadWanted {
    /** A success's too, in memory its next attempt uses again: for a content that is cut short. */
    object IfCut : HeadWanted

    object OnFailure : HeadWanted

    object Always : HeadWanted
}

/** The fields of an answer's head, copied into managed memory so they outlive the connection's read buffer. */
internal sealed interface HeadKept {
    object None : HeadKept

    class Of(
        val fields: FieldList,
    ) : HeadKept

    /** In memory the next attempt uses again. */
    class Octets(
        val octets: HeadOctets,
    ) : HeadKept
}

@OptIn(com.ditchoom.io.InternalIoApi::class)
private fun copied(from: com.ditchoom.sansio.Fields): FieldList {
    val list = FieldList(com.ditchoom.io.keptMemory())
    for (i in 0 until from.size) list.addBinary(from.name(i), from.value(i))
    return list
}
