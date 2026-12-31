@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
@file:OptIn(com.ditchoom.buffer.InternalBufferApi::class, com.ditchoom.io.InternalIoApi::class, InternalOutcomeApi::class)

package com.ditchoom.http.h3.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.forEachRunInPlace
import com.ditchoom.buffer.readText
import com.ditchoom.http.AbsoluteTarget
import com.ditchoom.http.Authority
import com.ditchoom.http.AuthorityRules
import com.ditchoom.http.BegunCall
import com.ditchoom.http.BodyBound
import com.ditchoom.http.BodyFit
import com.ditchoom.http.CallEvents
import com.ditchoom.http.ClientConnection
import com.ditchoom.http.ClientLane
import com.ditchoom.http.ConnectionStanding
import com.ditchoom.http.ContentLengthMismatch
import com.ditchoom.http.ContentOutlet
import com.ditchoom.http.FieldList
import com.ditchoom.http.FieldNames
import com.ditchoom.http.FieldNotAllowed
import com.ditchoom.http.HeadTooLarge
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.InternalHttpApi
import com.ditchoom.http.LaneStart
import com.ditchoom.http.MessageContent
import com.ditchoom.http.NamedFields
import com.ditchoom.http.NotProcessed
import com.ditchoom.http.ReceivedHead
import com.ditchoom.http.RequestAuthority
import com.ditchoom.http.RequestHead
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.ResponseEvents
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.Scheme
import com.ditchoom.http.Status
import com.ditchoom.http.TargetForm
import com.ditchoom.http.Trailers
import com.ditchoom.http.UnreadableContentLength
import com.ditchoom.http.Unsupported
import com.ditchoom.http.h3.H3Code
import com.ditchoom.http.h3.H3Fields
import com.ditchoom.http.h3.H3Stream
import com.ditchoom.http.h3.Http3DataPiece
import com.ditchoom.http.h3.Http3ErrorCode
import com.ditchoom.http.h3.Http3StreamException
import com.ditchoom.http.h3.Http3StreamWriter
import com.ditchoom.http.h3.Http3TransportException
import com.ditchoom.http.h3.Http3TransportFailure
import com.ditchoom.http.h3.Http3Violation
import com.ditchoom.http.h3.ResetWhy
import com.ditchoom.http.h3.SendsWatch
import com.ditchoom.http.h3.StreamGiven
import com.ditchoom.http.h3.asHttp3End
import com.ditchoom.http.h3.resetQuietly
import com.ditchoom.http.nameIs
import com.ditchoom.http.stopsRequestContent
import com.ditchoom.io.Begins
import com.ditchoom.io.ByteIn
import com.ditchoom.io.Deadline
import com.ditchoom.io.Lent
import com.ditchoom.io.read
import com.ditchoom.io.startOwed
import com.ditchoom.outcome.Busy
import com.ditchoom.outcome.BusyKind
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.InternalOutcomeApi
import com.ditchoom.outcome.LengthMismatch
import com.ditchoom.outcome.Limit
import com.ditchoom.outcome.LossKind
import com.ditchoom.outcome.RawCode
import com.ditchoom.outcome.TooLarge
import com.ditchoom.outcome.WireCode
import com.ditchoom.outcome.anotherLinkMayDo
import com.ditchoom.quic.PeerAnswering
import com.ditchoom.quic.QuicStreamClosedException
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.asEnd
import com.ditchoom.quic.tuning.FlowControl
import com.ditchoom.sansio.FieldName
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Put
import com.ditchoom.sansio.asEnd
import com.ditchoom.transport.Shutdown
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference

/**
 * One HTTP/3 connection as the call layer's [ClientConnection]: each [start] runs one request on its own QUIC stream, as a coroutine
 * of [scope], and hands the response to the exchange's [ResponseEvents]. HTTP/3 has no sans-io machine (QUIC owns the framing below
 * and the stream's flow control), so this is a suspending adapter over [Http3Connection], and says which rules of the lane it keeps:
 *
 * - **Events in order, once.** Interim heads, the final head, the content as kept pieces, then `ended` exactly once, last. Nothing is
 *   called back unless [start] answered [LaneStart.Started].
 * - **Content is lent, not copied, in the request direction.** The request's [MessageContent] is pulled on the exchange's coroutine; a
 *   piece it offers is written in place to the QUIC stream (DATA frames of the stream's own sender) and closed once written, or
 *   closed when the exchange ends first. Nothing is staged in a buffer of ours. In the response direction a piece is a copy in memory of the
 *   connection's injected factory: the QUIC reader's bytes are reused for its next frame, so it cannot hand them over.
 * - **What nobody reads is bounded.** The pieces of one answer that are handed on and not closed come to a quarter of the stream's first
 *   window ([HeldContent]); then its stream is not read, and QUIC's flow control holds the server back. Once the connection is over the
 *   rest of what it brought is handed on whatever is unread, at the most the stream's window, so that every call hears its end.
 * - **Memory comes from the injected factory** of the connection ([Http3Connection.bufferFactory]); this class allocates no byte array.
 * - **Pulling content waits for a wake.** A [MessageContent] that offers nothing is asked again after [flush], which the call layer
 *   (whoever made the content ready) calls; HTTP/1.1 and HTTP/2 are asked again at every flush of their driver, which HTTP/3 has none of.
 * - **Early answer.** An error status (4xx, 5xx) before the content went out stops it: only the sending side is reset with
 *   `H3_NO_ERROR`, the response goes on. Any other status keeps the exchange full duplex. The server's STOP_SENDING ends
 *   the content without a failure, whatever its code: the response's direction says what became of the request. The one exception is
 *   `H3_REQUEST_REJECTED` before any response began: nothing of the request was processed, and the call hears that at once.
 * - **Ends are the protocol's own.** A request the server did not act on (a GOAWAY at or below its stream, a reset with
 *   `H3_REQUEST_REJECTED`) ends with `End.PeerReset(H3_REQUEST_REJECTED)`, the HTTP/2 `REFUSED_STREAM` counterpart; any other reset
 *   ends with its code; a lost connection with the connection's own end; a violation of the peer with the [Http3Violation].
 * - **Closed, never Busy.** [start] answers [LaneStart.Closed] when the connection takes no more requests (closing, closed, or failed with a
 *   protocol error). The peer's stream limit is QUIC's: opening a request stream waits for the peer's MAX_STREAMS credit (`open(UntilClosed)`),
 *   so a call above the limit waits inside the connection, and the limit is followed as the peer changes it.
 *
 * The caller's cancellation is the scope's: an exchange whose coroutine is cancelled resets its stream with `H3_REQUEST_CANCELLED`
 * and ends with `End.WeReset`.
 */
@InternalHttpApi
internal class Http3Lane(
    private val connection: Http3Connection,
    private val scope: CoroutineScope,
    private val scheme: Scheme = Scheme.Https,
    /** The window a request's stream begins with, which what is held of its answer is a part of. */
    private val streamWindow: ByteCount = FlowControl.Default.initialMaxStreamDataBidiLocal,
) : ClientLane,
    ClientConnection {
    override val version: HttpVersion get() = HttpVersion.Http3

    private val active = AtomicInt(0)

    // Counts wakes: an exchange whose content offered nothing waits for the count to move past the one it read before it asked.
    private val wakes = MutableStateFlow(0)

    /** Asks every running exchange's content again: the call layer calls it when a [MessageContent] that offered nothing has more. */
    fun flush() = wakes.update { it + 1 }

    override fun start(
        request: RequestHead,
        content: MessageContent,
        events: ResponseEvents<ReceivedHead>,
    ): LaneStart {
        if (!connection.acceptsRequests) return LaneStart.Closed
        val bound = declaredLength(request.fields)
        if (bound.isInvalid) throw ContentLengthMismatch.Unreadable()
        if (content === MessageContent.None && bound.declaresContent) throw bound.mismatch(0)
        val target = RequestParts.of(request, scheme)
        active.fetchAndAdd(1).let { }
        val exchange = Exchange(target, request, content, events, bound, CallNotice.Silent)
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                exchange.run()
            } finally {
                release()
            }
        }
        return LaneStart.Started
    }

    private fun release() {
        active.fetchAndAdd(-1).let { }
        changes.update { it + 1 }
    }

    // ── the pool's side: ClientConnection ────────────────────────────────────────────────────────────────────────────

    // Moves on every change a waiting call or the end watcher cares about: a stream slot freed, a GOAWAY, the connection's end.
    private val changes = MutableStateFlow(0)
    private val over = CompletableDeferred<Failure>()
    private val finished = AtomicReference<ConnectionStanding>(ConnectionStanding.Open)

    /**
     * Starts the watches the pool's reads need (GOAWAY, whether the server answers, and the connection's end); the connector calls it once, right after the connection
     * is made. They tell the pool sooner; who waits in [awaitEnd] hears the end also when this lane's scope was over before it.
     */
    fun watching(): Http3Lane {
        scope.launch { connection.goAway.collect { changes.update { it + 1 } } }
        scope.launch { connection.answering.collect { changes.update { it + 1 } } }
        // Whoever waits notes the end too, so nobody depends on this one having run.
        @Suppress("LAUNCH_WITHOUT_END")
        scope.launch { noteEnd().let { } }
        return this
    }

    // The connection's end, as the pool's reads see it: whoever hears it first says it to the others.
    private suspend fun noteEnd(): Failure {
        val why = connection.awaitEnd().asFailure()
        if (finished.compareAndSet(ConnectionStanding.Open, ConnectionStanding.Ended(why))) {
            over.complete(why)
            changes.update { it + 1 }
        }
        return over.await()
    }

    // A close the lane asks for runs although its scope was cancelled first (an app that cancels and then shuts down): it starts regardless,
    // and the end is noted here too, since the watch that notes it lives in that scope.
    private fun closing(how: Shutdown) {
        scope.startOwed(begins = Begins.Always, work = {
            withContext(NonCancellable) {
                try {
                    connection.close(how).let { }
                } finally {
                    noteEnd().let { }
                }
            }
        }) { }
    }

    override val standing: ConnectionStanding
        get() {
            val now = finished.load()
            return when {
                now !is ConnectionStanding.Open -> now
                connection.goingAway || !connection.acceptsRequests || connection.isBesideVpn() -> ConnectionStanding.Draining
                // Seconds have passed without an answer as QUIC says so: a new call is better off elsewhere now, and this one ends only as it is idle.
                connection.answering.value is PeerAnswering.NotSince -> ConnectionStanding.Suspect(connection.now())
                else -> now
            }
        }

    override suspend fun awaitSign() {
        changes.first { standing !is ConnectionStanding.Suspect }.let { }
    }

    override fun peersTime(now: Nanos): Nanos = Nanos(now.raw - connection.heldBack().inWholeNanoseconds)

    override fun givesRoom(): Boolean = connection.givesRoom()

    override fun begin(
        request: RequestHead,
        content: MessageContent,
        events: CallEvents,
    ): BegunCall {
        // On the caller's thread: a head that breaks the pool's contract (no Host) throws here, not inside the connection's scope.
        val prepared = prepare(request, content)
        // Counted here, on the caller's thread: the end of this connection waits for every call that was begun, whether its body ran or not.
        val counted = prepared is Prepared.Ready && takeSlot()
        val job =
            // It always runs, even when it was given up before it began: it is what says the call's one last event.
            scope.startOwed(begins = Begins.Always, work = {
                when {
                    prepared is Prepared.Refused -> events.notProcessed(prepared.why)
                    !counted || !currentCoroutineContext().isActive -> events.notProcessed(NotProcessed(EndCode.None))
                    else -> {
                        val ready = prepared as Prepared.Ready
                        Exchange(ready.parts, request, content, events, ready.bound, CallNotice.Pool(events)).run()
                    }
                }
            }) { if (counted) release() }
        return Begun(job)
    }

    private inner class Begun(
        private val job: Job,
    ) : BegunCall {
        override fun contentReady() = flush()

        override fun leave() = job.cancel(CallerLeft())
    }

    // False when the connection takes no new call (closing, a GOAWAY, over); otherwise the call counts as running.
    private fun takeSlot(): Boolean {
        // Counted first, then looked at: a connection that ends in between sees this call and waits for it.
        active.fetchAndAdd(1).let { }
        if (over.isCompleted || connection.goingAway || !connection.acceptsRequests) {
            release()
            return false
        }
        return true
    }

    // QUIC sends from a copy of its own, made before a write of content returns, and a call that left ends the coroutine that writes it.
    override fun letGo(lent: ReadBuffer) = Unit

    override suspend fun drain() {
        closing(Shutdown.Graceful())
        val _ = awaitEnd() // drain waits for the end; its caller asked for no answer
    }

    override fun abort() {
        closing(Shutdown.Immediate)
    }

    override suspend fun awaitEnd(): Failure {
        val why = noteEnd()
        // Every call that ran heard its last event before its slot was released.
        changes.first { active.load() == 0 }
        return why
    }

    private sealed interface Prepared {
        class Ready(
            val parts: RequestParts,
            val bound: BodyBound,
        ) : Prepared

        class Refused(
            val why: Failure,
        ) : Prepared
    }

    private fun prepare(
        request: RequestHead,
        content: MessageContent,
    ): Prepared {
        val bound = declaredLength(request.fields)
        return when {
            bound.isInvalid -> Prepared.Refused(UnreadableContentLength)
            content === MessageContent.None && bound.declaresContent ->
                Prepared.Refused(LengthMismatch(bound.fold(none = { 0L }, exactly = { it }, invalid = { 0L }), 0))
            // A pool puts one Host field on every request it begins: a head without one breaks that contract ([NoAuthority] is thrown).
            else -> Prepared.Ready(RequestParts.of(request, scheme), bound)
        }
    }

    private fun Http3ConnectionEnd.asFailure(): Failure =
        when (this) {
            is Http3ConnectionEnd.ProtocolError -> error.violation
            is Http3ConnectionEnd.Ended -> end.asHttp3End()
        }

    private fun declaredLength(fields: Fields): BodyBound {
        var bound = BodyBound.None
        for (i in 0 until fields.size) {
            if (!fields.nameIs(i, FieldNames.ContentLength)) continue
            val v = fields.value(i)
            bound = bound.declare(v, v.position(), v.limit())
        }
        return bound
    }

    /** How far the answer of one request is, as its call heard it. */
    private sealed interface Answer {
        /** No head came, not an interim one either. */
        object NotBegun : Answer

        /** A head came, and none of its content. */
        object Head : Answer

        /** One piece of its content was handed on, a copy of its own: most answers are one. */
        object OnePiece : Answer

        /** More pieces follow, held in [held]. */
        class Pieces(
            val held: HeldContent,
        ) : Answer

        /** The call heard its end. */
        object Told : Answer
    }

    private inner class Exchange(
        private val parts: RequestParts,
        private val request: RequestHead,
        private val content: MessageContent,
        private val events: ResponseEvents<ReceivedHead>,
        private val bound: BodyBound,
        private val calls: CallNotice,
    ) {
        private var answer: Answer = Answer.NotBegun

        suspend fun run() {
            val sent = if (content === MessageContent.None) SendEnd.Finish else SendEnd.More
            val stream =
                try {
                    connection.openRequestStream(
                        request.method,
                        parts.scheme,
                        parts.authority,
                        parts.path,
                        WithoutHost.of(request.fields),
                        sent,
                        calls,
                    )
                } catch (e: CancellationException) {
                    say(End.WeReset(RawCode(Http3ErrorCode.REQUEST_CANCELLED)), Stage.Sent)
                    throw e
                } catch (t: Throwable) {
                    // Nothing of the request left: a stream that could not be opened.
                    say(t.asLaneEnd(Stage.Opening), Stage.Opening)
                    return
                }
            try {
                // RFC 9114 §5.2: a request on a stream at or above the GOAWAY's identifier was not processed. A request with no content is
                // one coroutine, cancelled by the handler itself; one with content has its upload as a child, so a scope of its own.
                if (sent == SendEnd.More) {
                    coroutineScope {
                        val answering = this
                        val goAwayWatch = connection.watchGoAway(stream.streamId.id) { answering.cancel(GoAwayRefused()) }
                        try {
                            exchange(
                                stream,
                                Upload.Running(launch(start = CoroutineStart.UNDISPATCHED) { upload(stream, answering) }),
                                goAwayWatch,
                            )
                        } finally {
                            goAwayWatch.dispose()
                        }
                    }
                } else {
                    val self = currentCoroutineContext().job
                    val goAwayWatch = connection.watchGoAway(stream.streamId.id) { self.cancel(GoAwayRefused()) }
                    try {
                        exchange(stream, Upload.None, goAwayWatch)
                    } finally {
                        goAwayWatch.dispose()
                    }
                }
                stream.endRequest(Http3ErrorCode.REQUEST_CANCELLED, ResetWhy.LeftUnread)
            } catch (e: CancellationException) {
                stream.endRequest(Http3ErrorCode.REQUEST_CANCELLED, ResetWhy.Cancelled)
                when (e) {
                    is GoAwayRefused -> tell(stream, refusedEnd)
                    // The upload said why it failed when it cancelled the answer.
                    is UploadFailed -> Unit
                    else -> {
                        tell(stream, End.WeReset(RawCode(Http3ErrorCode.REQUEST_CANCELLED)))
                        throw e
                    }
                }
            } catch (t: Throwable) {
                stream.endRequest(Http3ErrorCode.REQUEST_CANCELLED, ResetWhy.Cancelled)
                tell(stream, t.asLaneEnd(Stage.Sent))
            }
        }

        private suspend fun exchange(
            stream: H3Stream,
            uploading: Upload,
            goAwayWatch: DisposableHandle,
        ) {
            val view = HeadView(connection.bufferFactory)
            val response =
                try {
                    connection.readResponse(
                        stream,
                        request.method.token,
                    ) { status, fields -> view.over(status, fields).also { headCame(it) } }
                } catch (t: Throwable) {
                    uploading.cancelAndJoin()
                    throw t
                }
            try {
                headCame(view.over(response.status.code, response.namedHeaders))
                if (stopsRequestContent(response.status.code)) {
                    uploading.stopIfRunning { stream.resetSending(Http3ErrorCode.NO_ERROR, ResetWhy.AnsweredEarly) }
                }
                val end = handEachOn(response.body)
                val trailers = response.trailers()
                tell(
                    stream,
                    if (end is End.Threw) end.cause.asLaneEnd(Stage.Answered) else end,
                    Stage.Answered,
                    if (trailers is Trailers.Received) trailers.fields else Fields.Empty,
                )
                // An answer that came whole leaves the content going; after any other the call is over, and nobody gives more of it.
                if (end !== End.PeerFinished) uploading.cancelAndJoin()
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                tell(stream, t.asLaneEnd(Stage.Answered))
                uploading.cancelAndJoin()
            } finally {
                // The stream is the exchange's to end, once its content is over too.
                response.release()
            }
            // The exchange's response is over: a GOAWAY from here on refuses nothing of it.
            goAwayWatch.dispose()
            uploading.join()
        }

        /** Reads [content] to its end. Between two reads the stream waits for its reader once so much of it is unread ([HeldContent]). */
        private suspend inline fun handEachOn(content: ByteIn): End {
            while (true) {
                content.read(Deadline.UntilClosed) { while (remaining > 0) handOn(this) }.fold({ }, { return it.asEnd() })
                val now = answer
                if (now is Answer.Pieces) now.held.awaitRoom(over)
            }
        }

        /** [lent], or the next part of it, goes to the reader. */
        private fun handOn(lent: Lent) =
            when (val now = answer) {
                Answer.NotBegun, Answer.Head -> {
                    answer = Answer.OnePiece
                    events.piece(lent.retain())
                }
                Answer.OnePiece -> answer = Answer.Pieces(HeldContent(connection.bufferFactory, streamWindow))
                is Answer.Pieces -> events.piece(now.held.take(lent))
                Answer.Told -> lent.skip()
            }

        private fun headCame(head: ReceivedHead) {
            if (answer === Answer.NotBegun) answer = Answer.Head
            events.head(head)
        }

        // The request's content: pulled as it is offered, written in place, one piece at a time.
        private suspend fun upload(
            stream: H3Stream,
            answering: CoroutineScope,
        ) {
            val outlet = Outlet()
            var offered = 0L
            val piece = Http3DataPiece()
            stream.watchSends(calls)
            try {
                while (true) {
                    val seen = wakes.value
                    outlet.clear()
                    content.writeTo(outlet)
                    when (val staged = outlet.staged) {
                        is Staged.Piece -> {
                            // The piece is the connection's from here: closed once written, or by the clear below.
                            outlet.staged = Staged.Nothing
                            try {
                                staged.segments.forEachRunInPlace { run ->
                                    offered += run.remaining()
                                    if (bound.fitAfter(offered) == BodyFit.Exceeds) throw bound.mismatch(offered)
                                }
                                staged.segments.forEachRunInPlace { run ->
                                    Http3StreamWriter.writeBody(stream, run, piece, SendEnd.More, stream.writePolicy)
                                }
                            } finally {
                                staged.segments.close()
                            }
                        }
                        is Staged.End -> {
                            if (bound.fitAtEnd(offered) != BodyFit.Fits) throw bound.mismatch(offered)
                            if (staged.trailers.size == 0) stream.finish() else connection.writeTrailers(stream, staged.trailers)
                            if (answer !== Answer.Told) calls.requestLeft()
                            return
                        }
                        Staged.Nothing -> wakes.first { it != seen }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                outlet.clear()
                val end = if (t is ContentLengthMismatch) End.Threw(t) else t.asLaneEnd(Stage.Sent)
                val refused = answer === Answer.NotBegun && refusal(end, Stage.Sent) is Refusal.Certain
                if (stream.isStopByPeer(t) && end is End.PeerReset && !refused) {
                    if (answer !== Answer.Told) calls.requestStopped(end.code)
                    return
                }
                // Content that cannot be finished resets the request, so the server never reads it as whole.
                stream.resetQuietly(Http3ErrorCode.INTERNAL_ERROR, ResetWhy.HandlerFailed)
                tell(stream, end)
                answering.cancel(UploadFailed())
            }
        }

        /**
         * The request on [stream] ended with [end]. One the server's GOAWAY refuses, and answered nothing of, was not processed (RFC 9114
         * section 5.2), whatever its own end came to be on the way: the GOAWAY's id says so, not what the stream threw.
         */
        private fun tell(
            stream: H3Stream,
            end: End,
            stage: Stage = Stage.Sent,
            trailers: Fields = Fields.Empty,
        ) {
            val ofTheCaller = end is End.Threw && end.cause is ContentLengthMismatch
            val refused = answer === Answer.NotBegun && !ofTheCaller && connection.refusesRequestOn(stream.streamId.id)
            say(if (refused) refusedEnd else end, stage, trailers)
        }

        private fun say(
            end: End,
            stage: Stage,
            trailers: Fields = Fields.Empty,
        ) {
            val before = answer
            if (before === Answer.Told) return
            answer = Answer.Told
            if (before is Answer.Pieces) before.held.close()
            when (calls) {
                CallNotice.Silent -> events.ended(end, trailers)
                is CallNotice.Pool ->
                    // A server that answered some of it acted on it, whatever it says after: sent again, the request would run twice.
                    when (val why = if (before === Answer.NotBegun) refusal(end, stage) else Refusal.No) {
                        is Refusal.Certain -> calls.events.notProcessed(why.because)
                        Refusal.No -> events.ended(end, trailers)
                    }
            }
        }
    }

    // Takes the content's offers, one piece or the end at a time; a second offer is [Put.Full] and is made again next time.
    private class Outlet : ContentOutlet {
        var staged: Staged = Staged.Nothing

        // One holder for the end for the stream's life. A piece is one small object: ByteSegments is a value class with no empty value to
        // hold between offers, so reusing a holder needs one in :buffer-pool.
        private val endHolder = Staged.End()

        fun clear() {
            val now = staged
            if (now is Staged.Piece) now.segments.close()
            staged = Staged.Nothing
        }

        override fun piece(piece: ByteSegments): Put {
            if (staged !== Staged.Nothing) return Put.Full
            staged = Staged.Piece(piece)
            return Put.Taken
        }

        override fun finish(trailers: Fields): Put {
            if (staged !== Staged.Nothing) return Put.Full
            endHolder.trailers = trailers
            staged = endHolder
            return Put.Taken
        }
    }

    private sealed interface Staged {
        object Nothing : Staged

        class Piece(
            val segments: ByteSegments,
        ) : Staged

        class End : Staged {
            var trailers: Fields = Fields.Empty
        }
    }

    private enum class Stage { Opening, Sent, Answered }

    /** Who hears an exchange's start and its refusals: nobody (the lane of the contract) or the pool's call. */
    private sealed interface CallNotice :
        SendsWatch,
        StreamGiven {
        override fun streamGiven() = Unit

        override fun requestMoved() = Unit

        /** QUIC took the last of the request that will go. */
        fun requestLeft() = Unit

        /** The server took no more of the content, with [code]. */
        fun requestStopped(code: EndCode) = Unit

        object Silent : CallNotice

        class Pool(
            val events: CallEvents,
        ) : CallNotice {
            override fun streamGiven() = events.started()

            override fun requestMoved() = events.requestMoved()

            override fun requestLeft() = events.requestLeft()

            override fun requestStopped(code: EndCode) = events.requestStopped(code)
        }
    }

    private sealed interface Refusal {
        object No : Refusal

        class Certain(
            val because: Failure,
        ) : Refusal
    }

    /**
     * Whether the peer certainly did not act on a request that ended with [end] at [stage]: the server refused it (a GOAWAY at or below its
     * stream, `H3_REQUEST_REJECTED`), or its head never left (the connection ended, or the request cannot be carried: then the reason is
     * the request's own and no connection of this version can carry it). Anything else is the call's end as it is.
     */
    private fun refusal(
        end: End,
        stage: Stage,
    ): Refusal {
        if (end is End.PeerReset && end.code is WireCode && (end.code as WireCode).wire == Http3ErrorCode.REQUEST_REJECTED) {
            return Refusal.Certain(NotProcessed(end.code))
        }
        if (stage != Stage.Opening) return Refusal.No
        return when (end) {
            is End.PeerClosed -> Refusal.Certain(NotProcessed(end.code))
            is End.WeClosed -> Refusal.Certain(NotProcessed(end.code))
            // A peer that refused us for good refuses the next connection too: told as it is, so the request is not sent again.
            is End.Lost -> Refusal.Certain(if (end.anotherLinkMayDo) NotProcessed(EndCode.None) else end)
            is End.Threw ->
                when (val cause = end.cause) {
                    is Http3StreamException -> Refusal.Certain(cause.violation.asRejection())
                    is NoAuthority -> Refusal.Certain(Unsupported(HttpVersion.Http3))
                    is Http3TransportException ->
                        when (val refused = cause.failure) {
                            Http3TransportFailure.NotNow.OpenDeadlinePassed -> Refusal.Certain(Busy(BusyKind.Streams))
                            is Http3TransportFailure.NeverThis.TooLarge ->
                                Refusal.Certain(TooLarge(refused.neededBytes.inWholeBytes, refused.maxBytes.inWholeBytes))
                            else -> Refusal.No
                        }
                    else -> Refusal.No
                }
            else -> Refusal.No
        }
    }

    private fun Http3Violation.asRejection(): Failure =
        when (this) {
            is Http3Violation.Fields.ConnectionSpecificField -> FieldNotAllowed(FieldName(name))
            is Http3Violation.Fields.InvalidFieldName -> FieldNotAllowed(FieldName(name))
            is Http3Violation.Fields.FieldNameNotLowercase -> FieldNotAllowed(FieldName(name))
            is Http3Violation.Fields.InvalidFieldValue -> FieldNotAllowed(FieldName(name))
            is Http3Violation.Fields.FieldSectionExceedsPeerLimit ->
                HeadTooLarge(
                    Limit.MessageBytes,
                    sizeBytes.inWholeBytes,
                    limitBytes.inWholeBytes,
                )
            else -> Unsupported(HttpVersion.Http3)
        }

    private class CallerLeft : CancellationException("the caller left")

    /** The request has no Host field and no absolute-form target, so `:authority` has no source (RFC 9114 §4.3.1). */
    private class NoAuthority : IllegalArgumentException("an HTTP/3 request needs a Host field or an absolute-form target")

    private class UploadFailed : CancellationException("the request's content failed")

    /** The request's content going out beside the exchange, or none. */
    private sealed interface Upload {
        /** Cancels the upload if it is still going, then runs [then]; nothing if it is over or there was none. */
        suspend fun stopIfRunning(then: suspend () -> Unit)

        suspend fun cancelAndJoin()

        suspend fun join()

        data object None : Upload {
            override suspend fun stopIfRunning(then: suspend () -> Unit) = Unit

            override suspend fun cancelAndJoin() = Unit

            override suspend fun join() = Unit
        }

        class Running(
            private val job: Job,
        ) : Upload {
            override suspend fun stopIfRunning(then: suspend () -> Unit) {
                if (!job.isActive) return
                job.cancelAndJoin()
                then()
            }

            override suspend fun cancelAndJoin() = job.cancelAndJoin()

            override suspend fun join() = job.join()
        }
    }

    private class GoAwayRefused : CancellationException("the server's GOAWAY refused the request")

    private val refusedEnd = End.PeerReset(H3Code.RequestRejected)

    /** How a failure out of the exchange ends it, by [stage]: the peer's reset by its code, a lost connection by the connection's end. */
    private fun Throwable.asLaneEnd(stage: Stage): End =
        when (this) {
            is Http3StreamException ->
                when (val v = violation) {
                    is Http3Violation.StreamResetByPeer -> End.PeerReset(H3Code.decode(v.resetCode))
                    is Http3Violation.Message.StreamEndedBeforeHeaders -> End.Truncated(com.ditchoom.outcome.FrameKind.None, 0, 0)
                    else -> if (stage == Stage.Opening) End.Threw(this) else v
                }
            is Http3TransportException ->
                when (val f = failure) {
                    is Http3TransportFailure.Gone.ConnectionEnded -> f.end.asHttp3End()
                    is Http3TransportFailure.Gone.PeerStopped -> End.PeerReset(H3Code.decode(f.code.value))
                    is Http3TransportFailure.Gone.WriteDeadlinePassed -> End.Lost(LossKind.IdleTimeout)
                    is Http3TransportFailure.Gone.WriteCut, is Http3TransportFailure.Gone.ReadingStopped ->
                        End.WeReset(
                            RawCode(Http3ErrorCode.REQUEST_CANCELLED),
                        )
                    is Http3TransportFailure.NotNow.ReadDeadlinePassed -> End.Lost(LossKind.IdleTimeout)
                    else -> End.Threw(this)
                }
            is QuicStreamClosedException -> End.WeReset(RawCode(Http3ErrorCode.REQUEST_CANCELLED))
            else -> End.Threw(this)
        }

    /** The pseudo-field parts of a request head: where `:scheme`, `:authority` and `:path` come from (RFC 9114 §4.3.1). */
    private class RequestParts(
        val scheme: Scheme,
        val authority: Authority,
        val path: RequestTarget,
    ) {
        companion object {
            fun of(
                request: RequestHead,
                default: Scheme,
            ): RequestParts {
                AuthorityRules.checkSent(request.fields)
                if (request.targetForm == TargetForm.Absolute) {
                    val parts = AbsoluteTarget.of(request.method, request.target)
                    return when (val authority = parts.authority) {
                        is RequestAuthority.Named -> RequestParts(parts.scheme, authority.authority, parts.path)
                        RequestAuthority.Unnamed -> throw NoAuthority()
                    }
                }
                val fields = request.fields
                for (i in 0 until fields.size) {
                    if (!fields.nameIs(i, FieldNames.Host)) continue
                    val v = fields.value(i)
                    return RequestParts(default, Authority(v.readText(v.remaining())), request.target)
                }
                throw NoAuthority()
            }
        }
    }

    /** The request's fields without Host (`:authority` carries it). A view: nothing is copied. */
    private class WithoutHost private constructor(
        private val all: Fields,
        private val hostAt: Int,
    ) : Fields {
        override val size: Int get() = all.size - 1

        override fun name(index: Int): FieldName = all.name(if (index >= hostAt) index + 1 else index)

        override fun value(index: Int): ReadBuffer = all.value(if (index >= hostAt) index + 1 else index)

        companion object {
            fun of(fields: Fields): Fields {
                for (i in 0 until fields.size) if (fields.nameIs(i, FieldNames.Host)) return WithoutHost(fields, i)
                return fields
            }
        }
    }

    /** The head the exchange's events are lent, over the fields the connection read; one per exchange. */
    private class HeadView(
        private val factory: BufferFactory,
    ) : ReceivedHead {
        private var code = 0
        private var seen: NamedFields = H3Fields.None

        fun over(
            status: Int,
            fields: NamedFields,
        ): ReceivedHead {
            code = status
            seen = fields
            return this
        }

        override val status: Status get() = Status(code)
        override val version: HttpVersion get() = HttpVersion.Http3
        override val fields: NamedFields get() = seen

        override fun toHead(factory: BufferFactory): ResponseHead {
            val list = FieldList(factory)
            for (i in 0 until seen.size) list.addBinary(seen.name(i), seen.value(i))
            return ResponseHead(status, version, list)
        }

        override fun toString(): String = "ReceivedHead(HTTP/3 $code, fields=${seen.size})"
    }
}
