@file:OptIn(
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
    com.ditchoom.io.InternalIoApi::class,
    com.ditchoom.buffer.InternalBufferApi::class,
    kotlin.concurrent.atomics.ExperimentalAtomicApi::class,
    InternalHttpApi::class,
)

package com.ditchoom.http.h2.server

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.Decoder
import com.ditchoom.buffer.codec.FrameDetector
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.byteSegmentsOf
import com.ditchoom.http.ContentLengthMismatch
import com.ditchoom.http.ContentOutlet
import com.ditchoom.http.Expectation
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.FieldList
import com.ditchoom.http.FieldNotAllowed
import com.ditchoom.http.FieldRules
import com.ditchoom.http.InterimNotSent
import com.ditchoom.http.InternalHttpApi
import com.ditchoom.http.MessageContent
import com.ditchoom.http.RequestAuthority
import com.ditchoom.http.RequestEvents
import com.ditchoom.http.RequestHead
import com.ditchoom.http.Responded
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.Status
import com.ditchoom.http.StatusNotAllowedHere
import com.ditchoom.http.Trailers
import com.ditchoom.http.TrailersNotSent
import com.ditchoom.http.h2.H2Code
import com.ditchoom.http.h2.H2Stream
import com.ditchoom.http.h2.RequestKind
import com.ditchoom.http.interimNotSent
import com.ditchoom.http.server.ClippedSends
import com.ditchoom.http.server.ContentClip
import com.ditchoom.http.server.ServerRequest
import com.ditchoom.http.server.ServerResponseBody
import com.ditchoom.http.trailersNotSent
import com.ditchoom.io.Deadline
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.Lent
import com.ditchoom.io.OwedWork
import com.ditchoom.io.ReceiveStream
import com.ditchoom.io.ScopedReads
import com.ditchoom.io.ScopedSends
import com.ditchoom.io.WorkEnd
import com.ditchoom.io.letGo
import com.ditchoom.io.pipe.PieceInbox
import com.ditchoom.io.pipe.StreamEnder
import com.ditchoom.io.pipe.TunnelPipe
import com.ditchoom.outcome.End
import com.ditchoom.outcome.LengthMismatch
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.TransferFailed
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.Put
import kotlinx.coroutines.CompletableDeferred
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference

/** What the handler asked of the lane for the final response: nothing yet, the head, or already applied. */
internal sealed interface RespondAsk {
    object None : RespondAsk

    class Head(
        val head: ResponseHead,
        val content: MessageContent,
    ) : RespondAsk

    object Applied : RespondAsk
}

/** A reset the handler asked for, or the stream's release asked for. */
internal sealed interface ServerResetAsk {
    object None : ServerResetAsk

    class Asked(
        val code: H2Code,
    ) : ServerResetAsk

    /** The handler threw [cause]. */
    class Threw(
        val cause: Throwable,
    ) : ServerResetAsk

    object Applied : ServerResetAsk
}

/** An interim head the handler waits to have written, and its answer. */
internal sealed interface InterimAsk {
    object None : InterimAsk

    class Head(
        val head: ResponseHead,
        val answer: CompletableDeferred<Outcome<Unit, InterimNotSent>>,
    ) : InterimAsk
}

/** Whether the handler wanted the request's content on a request that expects `100 Continue` (RFC 9110 section 10.1.1), and whether it was told. */
internal sealed interface ContinueAsk {
    object Not : ContinueAsk

    object Wanted : ContinueAsk

    object Applied : ContinueAsk
}

/** Where the handler of a stream is: running, returned (the lane is to be told), or the machine was told. */
private sealed interface HandlerState {
    object Running : HandlerState

    object Returned : HandlerState

    object Told : HandlerState
}

/** Whether the stream is over, and the end it came to. */
private sealed interface StreamOver {
    object Not : StreamOver

    class With(
        val end: End,
    ) : StreamOver
}

private sealed interface Done {
    object Not : Done

    object Yes : Done
}

/**
 * One request stream of the server, as the lane and its handler share it: the lane's side is the request's events and the response's
 * content (the connection's [com.ditchoom.http.h2.H2Server] calls them on its lane); the handler's side is [pipe], which carries the
 * request's pieces in place and the response's pieces lent as they are, and three atomic asks the lane applies at its next flush. No
 * lock: the words the two sides share are atomics, and no piece is wrapped or copied.
 */
@ExperimentalHttpApi
@ExperimentalIoApi
internal class ServerLane(
    val core: ServedCore,
    val id: H2Stream,
    val head: RequestHead,
    val kind: RequestKind,
) : RequestEvents,
    MessageContent,
    StreamEnder,
    OwedWork {
    val pipe = TunnelPipe(core.pipes.factory, core.clock, H2_FRAME_BYTES)
    val respond = AtomicReference<RespondAsk>(RespondAsk.None)
    val reset = AtomicReference<ServerResetAsk>(ServerResetAsk.None)
    private val interim = AtomicReference<InterimAsk>(InterimAsk.None)
    val expectation: Expectation = Expectation.of(head)
    private val continueAsk = AtomicReference<ContinueAsk>(ContinueAsk.Not)

    /** How the answer ended: completed on the lane, once. */
    val responded = CompletableDeferred<Responded>()
    private val over = AtomicReference<StreamOver>(StreamOver.Not)
    private val trailers = AtomicReference<Trailers>(Trailers.NotReached)
    private val sent = AtomicLong(0L)
    private val taken = AtomicReference<Done>(Done.Not)
    private val whole = AtomicReference<Done>(Done.Not)
    private val released = AtomicReference<Done>(Done.Not)
    private val handler = AtomicReference<HandlerState>(HandlerState.Running)

    private var finished = false

    init {
        core.pipes.streamOpened()
        pipe.wakeWith(core.session.laneWake)
        pipe.endWith(this)
    }

    /** The request's handler, as its connection runs it. */
    override suspend fun work() = core.serve(this)

    /** The machine keeps the stream's place until it is told that the handler is done. */
    override fun onEnd(how: WorkEnd) = release()

    // ── the handler's side ───────────────────────────────────────────────────────────────────────────────────────────

    /** The handler's answer: false when it already answered (its first one stands). */
    fun answer(
        with: ResponseHead,
        content: MessageContent,
    ): Boolean {
        if (!respond.compareAndSet(RespondAsk.None, RespondAsk.Head(with, content))) return false
        // A response to HEAD, or with a status that forbids content (204, 304), has none (RFC 9110 section 6.4.1): the connection never
        // pulls what the handler writes. Nothing of it reaches the pipe: the handler's sends are clipped ([ResponseBodyHandle]).
        pipe.wake()
        return true
    }

    fun askReset(code: H2Code) = askReset(ServerResetAsk.Asked(code), code)

    /** The handler threw [cause]: its own stream is reset (RFC 9113 section 5.4.2), never the connection, and the observer hears the throw. */
    fun handlerThrew(cause: Throwable) = askReset(ServerResetAsk.Threw(cause), H2Code.InternalError)

    private fun askReset(
        ask: ServerResetAsk,
        code: H2Code,
    ) {
        if (reset.compareAndSet(ServerResetAsk.None, ask)) {
            pipe.endWrites(End.WeReset(code))
            pipe.wake()
        }
    }

    /** The handler is done with the stream: what is unread is closed, and a stream still running is reset with CANCEL. Safe to call twice. */
    fun release() {
        if (!released.compareAndSet(Done.Not, Done.Yes)) return
        // The handler is done, however it ended: the machine keeps the stream's place until it is told (rapid-reset accounting).
        handler.store(HandlerState.Returned)
        pipe.wake()
        pipe.leave()
        if (over.load() === StreamOver.Not) askReset(H2Code.Cancel)
        // After the reset: it lets go of the write in flight, whose run goes back to the connection's pool, and the pool is emptied last.
        core.pipes.streamClosed()
        val kept = trailers.load()
        if (kept is Trailers.Received) kept.fields.let { if (it is FieldList) it.release() }
        head.fields.let { if (it is FieldList) it.release() }
    }

    /**
     * The handler asked for the request's content (the first read). On a request that expects `100 Continue` the connection says so at its next
     * flush; on any other, nothing happens. A handler that answers without reading never calls this, so the client's content is never invited.
     */
    fun contentWanted() {
        if (expectation !== Expectation.Continue) return
        if (continueAsk.compareAndSet(ContinueAsk.Not, ContinueAsk.Wanted)) pipe.wake()
    }

    fun trailers(): Trailers = if (pipe.endRead() is PieceInbox.Peer.Over) trailers.load() else Trailers.NotReached

    val reads: ScopedReads get() = pipe.reads
    val sends: ScopedSends get() = pipe.sends

    suspend fun closeWrite(fields: Fields): Outcome<Unit, TrailersNotSent> {
        for (i in 0 until fields.size) {
            val name = fields.name(i)
            if (name.text.startsWith(':') || FieldRules.isConnectionSpecificName(name)) return Outcome.failed(FieldNotAllowed(name))
        }
        if (fields.size == 0) return pipe.closeWrite().fold({ Outcome.Ok }, { Outcome.failed(trailersNotSent(it)) })
        pendingTrailers.store(fields)
        return pipe.closeWrite().fold({ Outcome.Ok }, { Outcome.failed(trailersNotSent(it)) })
    }

    private val pendingTrailers = AtomicReference<Fields>(Fields.Empty)

    /** The final response was handed to the connection (true) or refused (false, [responded] says why): the handler may write the content now. */
    fun taken(): Boolean = taken.load() === Done.Yes

    // ── the lane's side: asks applied at a flush ────────────────────────────────────────────────────────────────────

    /** Applies what the handler asked since the last flush to [server]. Lane only. */
    fun apply(server: com.ditchoom.http.h2.H2Server) {
        if (handler.load() === HandlerState.Returned) {
            handler.store(HandlerState.Told)
            server.handlerReturned(id)
        }
        when (val ask = reset.load()) {
            ServerResetAsk.None, ServerResetAsk.Applied -> Unit
            is ServerResetAsk.Asked -> return resetNow { server.reset(id, ask.code) }
            is ServerResetAsk.Threw -> return resetNow { server.handlerThrew(id, ask.cause) }
        }
        val answerAsk = respond.load()
        if (answerAsk is RespondAsk.Head) {
            respond.store(RespondAsk.Applied)
            applyHead(server, answerAsk.head, answerAsk.content)
        }
        val interimAsk = interim.load()
        if (interimAsk is InterimAsk.Head) applyInterim(server, interimAsk)
        if (continueAsk.load() === ContinueAsk.Wanted) applyContinue(server)
    }

    private inline fun resetNow(tell: () -> Unit) {
        reset.store(ServerResetAsk.Applied)
        respond.store(RespondAsk.Applied)
        tell()
    }

    // 100 Continue (RFC 9110 section 10.1.1): only while the request's content is still owed and no final head was asked. The machine itself
    // refuses an interim head once the stream is answered.
    private fun applyContinue(server: com.ditchoom.http.h2.H2Server) {
        if (respond.load() !== RespondAsk.None || pipe.endRead() is PieceInbox.Peer.Over) {
            continueAsk.store(ContinueAsk.Applied)
            return
        }
        // Busy: another interim head is waiting to be written; asked again at the next flush.
        if (server.interim(id, ResponseHead(Status.Continue, com.ditchoom.http.HttpVersion.Http2, Fields.Empty)) !==
            com.ditchoom.http.h2.H2Answer.Busy
        ) {
            continueAsk.store(ContinueAsk.Applied)
        }
    }

    private fun applyHead(
        server: com.ditchoom.http.h2.H2Server,
        with: ResponseHead,
        content: MessageContent,
    ) {
        val answer =
            try {
                server.respond(id, with, content)
            } catch (e: com.ditchoom.http.h2.ConnectionSpecificField) {
                responded.complete(Responded.NotSent(FieldNotAllowed(e.name)))
                pipe.endWrites(End.WeReset(H2Code.InternalError))
                return
            } catch (e: ContentLengthMismatch) {
                val why =
                    when (e) {
                        is ContentLengthMismatch.Counted -> LengthMismatch(e.declared, e.offered)
                        is ContentLengthMismatch.Unreadable -> com.ditchoom.http.UnreadableContentLength
                    }
                responded.complete(Responded.NotSent(why))
                pipe.endWrites(End.WeReset(H2Code.InternalError))
                return
            }
        when (answer) {
            com.ditchoom.http.h2.H2Answer.Taken -> taken.store(Done.Yes)
            // The stream is over (reset by the peer, or by us): its end completes [responded].
            com.ditchoom.http.h2.H2Answer.StreamGone -> Unit
            com.ditchoom.http.h2.H2Answer.Closed -> responded.complete(Responded.NotSent(core.endOfConnection()))
            com.ditchoom.http.h2.H2Answer.WrongStatus -> {
                responded.complete(Responded.NotSent(StatusNotAllowedHere(with.status)))
                pipe.endWrites(End.WeReset(H2Code.InternalError))
            }
            com.ditchoom.http.h2.H2Answer.Busy -> Unit
        }
    }

    private fun applyInterim(
        server: com.ditchoom.http.h2.H2Server,
        ask: InterimAsk.Head,
    ) {
        val answer =
            try {
                server.interim(id, ask.head)
            } catch (e: com.ditchoom.http.h2.ConnectionSpecificField) {
                interim.store(InterimAsk.None)
                ask.answer.complete(Outcome.failed(FieldNotAllowed(e.name)))
                return
            }
        val told: Outcome<Unit, InterimNotSent> =
            when (answer) {
                com.ditchoom.http.h2.H2Answer.Busy -> return // Asked again at the next flush.
                com.ditchoom.http.h2.H2Answer.Taken -> Outcome.Ok
                com.ditchoom.http.h2.H2Answer.WrongStatus -> Outcome.failed(StatusNotAllowedHere(ask.head.status))
                com.ditchoom.http.h2.H2Answer.StreamGone -> Outcome.failed(whyNoInterim(ask.head.status))
                com.ditchoom.http.h2.H2Answer.Closed -> Outcome.failed(interimNotSent(core.endOfConnection()))
            }
        // The place is free before the handler is told: it may ask for its next interim head at once, from another thread.
        interim.store(InterimAsk.None)
        ask.answer.complete(told)
    }

    // No interim head comes after the final one: the caller's mistake, whatever became of the stream since.
    private fun whyNoInterim(status: Status): InterimNotSent {
        if (taken()) return StatusNotAllowedHere(status)
        val now = over.load()
        return InterimNotSent.Ended(if (now is StreamOver.With) now.end else End.Lost(com.ditchoom.outcome.LossKind.Other))
    }

    /** The handler asks for an interim [head]; [InterimAsk.Head.answer] has what came of it. */
    suspend fun interim(head: ResponseHead): Outcome<Unit, InterimNotSent> {
        val ask = InterimAsk.Head(head, CompletableDeferred())
        interim.store(ask)
        pipe.wake()
        // The lane answers no ask made after its stream ended.
        answerInterimOfAnOver()
        return ask.answer.await()
    }

    // The stream is over: the interim head asked for, if any, has its answer. Asked and ended each look at the other's word, so one of them sees it.
    private fun answerInterimOfAnOver() {
        val waiting = interim.load()
        if (isOver() && waiting is InterimAsk.Head) waiting.answer.complete(Outcome.failed(whyNoInterim(waiting.head.status)))
    }

    /** The whole response was written, its end included. */
    fun wasSent(): Boolean = whole.load() === Done.Yes

    /** How many content bytes the connection took. */
    fun sentBytes(): ByteCount = sent.load().bytes

    /** The stream is over, as the lane saw it. */
    fun isOver(): Boolean = over.load() !== StreamOver.Not

    /** Over, and the machine was told its handler returned: nothing more to apply. */
    fun isFinished(): Boolean = isOver() && handler.load() === HandlerState.Told

    // ── the request, on the lane ─────────────────────────────────────────────────────────────────────────────────────

    override fun piece(content: ByteSegments) = pipe.deliver(content)

    override fun contentEnded(
        end: End,
        trailers: Fields,
    ) {
        if (end === End.PeerFinished) this.trailers.store(if (trailers.size == 0) Trailers.None else Trailers.Received(copyOf(trailers)))
        pipe.readsEnded(end)
    }

    override fun ended(end: End) {
        over.store(StreamOver.With(end))
        if (end !== End.WeFinished) pipe.endWrites(end)
        if (end === End.WeFinished) whole.store(Done.Yes)
        val answer =
            when {
                end === End.WeFinished -> Responded.Sent(sent.load().bytes)
                end is End.WeReset -> Responded.Reset(end.code)
                end is End.PeerReset -> Responded.Reset(end.code)
                taken.load() === Done.Yes -> Responded.SentNoAck(end, sent.load().bytes)
                else -> Responded.NotSent(end)
            }
        responded.complete(answer)
        core.exchangeOver()
        answerInterimOfAnOver()
    }

    private fun copyOf(fields: Fields): FieldList {
        val list = FieldList(core.memory)
        for (i in 0 until fields.size) list.addBinary(fields.name(i), fields.value(i))
        return list
    }

    // ── the response's content, on the lane ──────────────────────────────────────────────────────────────────────────

    override fun writeTo(out: ContentOutlet) {
        try {
            offer(out)
        } catch (_: ContentLengthMismatch) {
            // The content is not the length its head declared: the stream ends, and the writer's write fails with our reset.
            askReset(H2Code.InternalError)
        }
    }

    private fun offer(out: ContentOutlet) {
        while (!finished) {
            when (val step = pipe.takeOutbound()) {
                TunnelPipe.NONE -> return
                TunnelPipe.FINISH ->
                    if (out.finish(pendingTrailers.load()) == Put.Full) return else finished = true
                else -> {
                    val segments = byteSegmentsOf(step)
                    val size = segments.size
                    try {
                        if (out.piece(segments) == Put.Full) return pipe.noRoom(step)
                    } catch (e: ContentLengthMismatch) {
                        pipe.noRoom(step)
                        throw e
                    }
                    sent.addAndFetch(size.inWholeBytes).let { }
                }
            }
        }
    }

    // ── the stream's ends, for the pipe: a write that cannot be taken back resets the stream ────────────────────────

    override fun closed() = Unit

    override fun aborted() = askReset(H2Code.Cancel)

    override fun letGo(lent: ReadBuffer) = core.session.letGo(lent)

    companion object {
        /** RFC 9113 section 4.2: no peer asks for less than this, so a piece of this size is never split by a frame. */
        const val H2_FRAME_BYTES = 16384
    }
}

/** The request a handler reads. */
@ExperimentalHttpApi
@ExperimentalIoApi
internal class ServerRequestHandle(
    private val lane: ServerLane,
) : ServerRequest {
    override val head: RequestHead get() = lane.head

    // The head's Host is `:authority` when the request had one (H2ReceivedRequest.toHead). Built when asked: most handlers do not.
    override val authority: RequestAuthority get() = RequestAuthority.ofHost(lane.head.fields)

    override val body: ReceiveStream = RequestBodyView(lane)

    override fun trailers(): Trailers = lane.trailers()
}

@ExperimentalHttpApi
@ExperimentalIoApi
private class RequestBodyView(
    private val lane: ServerLane,
) : ScopedReads(),
    ReceiveStream {
    // One object is the stream and its reads: a wait of the lane's reads is reachable from here alone, so no verb can wait past the server's bound.
    private val reads: ScopedReads get() = lane.reads

    override val readPolicy: Deadline get() = lane.core.options.readPolicy

    @com.ditchoom.io.InternalIoApi
    override val scopedReads: ScopedReads
        get() {
            // Every read verb comes through here: the first one is the handler asking for the content.
            lane.contentWanted()
            return this
        }

    /** The nearer end of the read's own wait and the server's for a request's content. */
    private fun bounded(policy: Deadline): Deadline =
        when (val most = readPolicy) {
            Deadline.UntilClosed -> policy
            is Deadline.Within -> if (policy is Deadline.Within && policy.duration < most.duration) policy else most
        }

    override suspend fun takeWaiting(
        policy: Deadline,
        atLeast: Int,
    ): Any = reads.takeWaiting(bounded(policy), atLeast)

    override suspend fun <D> frameWaiting(
        decoder: D,
        maxFrameBytes: ByteCount,
        policy: Deadline,
    ): Any where D : Decoder<*>, D : FrameDetector = reads.frameWaiting(decoder, maxFrameBytes, bounded(policy))

    override val keepsIn: BufferFactory get() = reads.keepsIn

    override val lent: Lent get() = reads.lent

    override val decoded get() = reads.decoded

    override fun takeNow(atLeast: Int): Any = reads.takeNow(atLeast)

    override fun landed(
        answer: Any,
        atLeast: Int,
    ): Any = reads.landed(answer, atLeast)

    override fun waitThrew(thrown: Throwable): Any = reads.waitThrew(thrown)

    override fun blockThrew() = reads.blockThrew()

    override fun readDone() = reads.readDone()

    override fun <D> frameNow(
        decoder: D,
        maxFrameBytes: ByteCount,
    ): Any where D : Decoder<*>, D : FrameDetector = reads.frameNow(decoder, maxFrameBytes)

    override fun frameDone() = reads.frameDone()

    override fun close() = reads.close()
}

@ExperimentalHttpApi
@ExperimentalIoApi
internal class ResponseBodyHandle(
    private val lane: ServerLane,
    clip: ContentClip,
) : ServerResponseBody {
    override val writePolicy: Deadline get() = lane.core.options.writePolicy

    // A response to HEAD or with a status that forbids content never carries what the handler writes: its sends are clipped.
    @com.ditchoom.io.InternalIoApi
    override val scopedSends: ScopedSends = if (clip === ContentClip.Pass) lane.sends else ClippedSends(lane.sends, clip)

    override suspend fun closeWrite(): Outcome<Unit, TransferFailed> = lane.pipe.closeWrite()

    override suspend fun closeWrite(trailers: Fields): Outcome<Unit, TrailersNotSent> = lane.closeWrite(trailers)
}
