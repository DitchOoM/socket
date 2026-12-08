package com.ditchoom.http.client

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.http.ContentOutlet
import com.ditchoom.http.ContentTooLarge
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.FieldList
import com.ditchoom.http.FieldNames
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.Later
import com.ditchoom.http.NotProcessed
import com.ditchoom.http.Refused
import com.ditchoom.http.RequestContent
import com.ditchoom.http.RequestHead
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.ResponseEvents
import com.ditchoom.http.RetryHint
import com.ditchoom.http.Status
import com.ditchoom.http.StatusClass
import com.ditchoom.http.Undecodable
import com.ditchoom.http.h1.Begun
import com.ditchoom.http.h1.ReceivedResponse
import com.ditchoom.http.valueBytes
import com.ditchoom.outcome.Busy
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Evidence
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.LossKind
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.Rejected
import com.ditchoom.outcome.Unavailable
import com.ditchoom.sansio.FieldName
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.Kept
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Op
import com.ditchoom.sansio.Put
import com.ditchoom.sansio.Seq
import com.ditchoom.sansio.Settle
import com.ditchoom.sansio.asEnd
import com.ditchoom.sansio.call.Attempt
import com.ditchoom.sansio.call.CallId
import com.ditchoom.sansio.call.CallInfo
import com.ditchoom.sansio.call.CallResult
import com.ditchoom.sansio.call.Repeat
import com.ditchoom.sansio.call.ReplaySafety
import com.ditchoom.sansio.call.Resume
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletionHandler
import kotlinx.coroutines.MainCoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.concurrent.atomics.AtomicInt
import kotlin.coroutines.Continuation
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.resume
import kotlin.time.Duration.Companion.seconds
import com.ditchoom.sansio.Outcome as Settlement

/**
 * One call of a generated method, staged: the request target and fields ([path], [segment], [query], [header]), the
 * content ([body]), then [receive] (the content decoded whole) or [receiveEach] (the content streamed to a handler),
 * which run the call through the client's interceptors and answer. Pooled by its [Http] and valid from [Http.begin]
 * until that call returns; generated code is its only caller.
 *
 * It is also the call's [CallInfo] and terminal [Attempt], the connection's [Op], and the [ResponseEvents] and
 * [RequestContent] of its exchange: one object per call in flight, reused, so a call allocates only what its values
 * need (the target text, the head, the decoded value).
 */
@ExperimentalHttpApi
@HttpBindingApi
public class Exchange internal constructor(
    private val http: Http,
) : Op(),
    CallInfo,
    Attempt<Any> {
    private val pool = http.core.pool
    private val settings = http.core.settings
    private val maxContent = settings.maxContentBytes
    private val authority = http.core.authority.text
    private val claimed = AtomicInt(0)
    private val bound = http.arounds.wrap(this, this)

    // ── the request, built by the caller ─────────────────────────────────────────────────────────────────────────
    private var route: Route = NoRoute
    private val target = StringBuilder(64)
    private var queries = 0
    private val buffers = http.core.buffers
    private val fields = FieldList(buffers)
    private val digits = StringBuilder(20)
    private var head: RequestHead = NoHead
    private var content: ReadBuffer = ReadBuffer.EMPTY_BUFFER
    private var contentFrom = 0
    private var hasContent = 0
    private var decoder: BodyDecoder<Any> = Bodies.Discard

    /** The handler of a streamed call ([receiveEach]), or [NoHandler] for a decoded one; [OnLane] for one on the lane. */
    private var handler: FlowCollector<ReadBuffer> = NoHandler

    /** The handler of a call streamed on the connection's thread ([PieceDelivery.ConnectionThread]). */
    private var onLane: PieceHandler = NoPieceHandler

    /** What the handler on the lane did: [LaneHandled.Threw] once it threw (written by the lane before it resumes). */
    private var laneHandled: LaneHandled = LaneHandled.Clean
    private val stream = BodyStream()
    override var id: CallId = CallId(0)
        private set
    override var replay: ReplaySafety = ReplaySafety.Unsafe
        private set
    override val resume: Resume get() = Resume.FromStart

    // ── one attempt: written on the lane, read by the caller after it resumes ───────────────────────────────────

    /** The connection lent to this call, or [Slot.Vacant] between calls. */
    internal var conn: Slot = Slot.Vacant
    internal var lease = 0L
    private var idleNanos = Pool.FRESH

    /** 0 on a call's first try, 1 on its one retry on a fresh connection: a field, not a frame's local. */
    private var tries = 0

    /** How far [receive] is without a frame of its own: [S_WHOLE], [S_TRIED] or [S_RETRY]. */
    private var stage = S_WHOLE
    private var result: CallResult<Any> = NO_RESULT
    private var seq = Seq(0)
    private var waiter: Continuation<Unit> = NoWaiter
    private var offered = OFFER_NONE
    private var sent = 0
    private var outcome = O_NONE
    private var end: Failure = End.WeFinished
    private var status = 0
    private var keepAlive = Pool.NO_KEEP_ALIVE
    private var hint: RetryHint = RetryHint.Unstated
    private var received = 0L
    private var pieces = 0
    private var held: Kept = NoKept
    private var assembled: PlatformBuffer = buffers.allocate(0)
    private var tooLarge = 0

    /**
     * [ON_CALLER] once a streamed call's 2xx head arrived: its pieces go to [stream] and its caller was resumed.
     * [ON_LANE] for one handled on the lane: its pieces go to [onLane], and its caller is resumed when it ends. Lane only.
     */
    private var streaming = 0

    /** 1 when a streamed call left its content before the end (a throw, a cancel): the exchange is not pooled again. */
    private var abandoned = 0

    private val cancelled: CompletionHandler = { abandon() }

    /** Whether the lane or a caller that left releases the attempt's content: exactly one of them. */
    private val handover = Handover()

    /** The exchange's side of the connection machine: its response, and its request content. */
    private val wire =
        object : ResponseEvents<ReceivedResponse>, RequestContent {
            override fun head(response: ReceivedResponse) = onHead(response)

            override fun piece(content: Kept) = onPiece(content)

            override fun ended(
                end: End,
                trailers: Fields,
            ) = onResponseEnded(end)

            override fun writeTo(out: ContentOutlet) = writeContent(out)
        }

    internal fun claim(): Boolean = claimed.compareAndSet(0, 1)

    internal fun begin(
        route: Route,
        id: Long,
    ) {
        this.route = route
        this.id = CallId(id)
        replay = route.replay
        target.setLength(0)
        queries = 0
        fields.clear()
        fields.add(FieldNames.Host, authority)
        for (i in route.names.indices) fields.add(route.names[i], route.values[i])
        content = ReadBuffer.EMPTY_BUFFER
        hasContent = 0
    }

    /** Appends [literal] to the target as it is: a path or query part checked when the API was processed. */
    public fun path(literal: String) {
        target.append(literal)
        if (queries == 0 && literal.indexOf('?') >= 0) queries = 1
    }

    /** Appends [value] as one percent-encoded path segment. */
    public fun segment(value: CharSequence): Unit = percentEncode(value, target, ::keptInSegment)

    /** Appends [value] as a path segment: its decimal digits. */
    public fun segment(value: Long) {
        target.append(value)
    }

    /** Appends [value], already percent-encoded, to the path; `/` stays a separator. */
    public fun rawPath(value: CharSequence): Unit = percentEncode(value, target, ::keptInRawPath)

    /** Adds the query parameter [name]=[value], both percent-encoded. */
    public fun query(
        name: String,
        value: CharSequence,
    ) {
        querySeparator()
        percentEncode(name, target, ::keptInQuery)
        target.append('=')
        percentEncode(value, target, ::keptInQuery)
    }

    /** Adds the query parameter [name]=[value] in decimal. */
    public fun query(
        name: String,
        value: Long,
    ) {
        querySeparator()
        percentEncode(name, target, ::keptInQuery)
        target.append('=')
        target.append(value)
    }

    private fun querySeparator() {
        target.append(if (queries == 0) '?' else '&')
        queries++
    }

    /**
     * Adds the field [name]: [value]. `Idempotency-Key` makes the call replay-safe.
     *
     * @throws com.ditchoom.http.InvalidSyntax when [value] is not a field value.
     * @throws FieldReserved when [name] is one the connection writes itself.
     */
    public fun header(
        name: FieldName,
        value: CharSequence,
    ) {
        checkNotReserved(name)
        fields.add(name, value)
        if (isIdempotencyKey(name)) replay = ReplaySafety.Safe
    }

    /** Adds the field [name] with [value] in decimal. */
    public fun header(
        name: FieldName,
        value: Long,
    ) {
        digits.setLength(0)
        digits.append(value)
        header(name, digits)
    }

    /** The request's content: [value] written by [encoder], now (off a main thread), and kept for a retry. */
    public suspend fun <B> body(
        encoder: BodyEncoder<B>,
        value: B,
    ) {
        val bytes = offMain { encoder.encode(value, buffers) }
        content = bytes
        contentFrom = bytes.position()
        hasContent = 1
        fields.add(FieldNames.ContentType, encoder.contentType)
        digits.setLength(0)
        digits.append(bytes.remaining())
        fields.add(FieldNames.ContentLength, digits)
    }

    /**
     * Runs the call through the client's interceptors and answers: the content decoded by [decoder] for a 2xx, else
     * why not. The exchange goes back to its pool when this returns, and is dropped when the caller is cancelled.
     */
    @Suppress("UNCHECKED_CAST")
    public suspend inline fun <T : Any> receive(decoder: BodyDecoder<T>): Outcome<T> {
        // Inlined: a suspend function that answers an Outcome is never a tail call on the JVM, so the generated method
        // has a frame, and the wait for the response is in that one.
        if (start(decoder)) suspendCancellableCoroutine { submit(it) }
        if (!settle(currentCoroutineContext())) finish()
        return take() as Outcome<T>
    }

    /** The first attempt sent without waiting: false when there is nothing to wait for yet. */
    @PublishedApi
    internal fun start(decoder: BodyDecoder<*>): Boolean {
        prepare(decoder)
        tries = 0
        stage = S_WHOLE
        if (bound !== this || pool.tryAcquire(this, false) != Pool.GOT) return false
        stage = S_TRIED
        return place()
    }

    /** The first attempt's answer, when it is this call's and [context] may decode it; false leaves it to [finish]. */
    @PublishedApi
    internal fun settle(context: CoroutineContext): Boolean {
        if (stage == S_WHOLE) return false
        if (retryFresh()) {
            stage = S_RETRY
            return false
        }
        if (isMain(context)) return false
        result = answer()
        return true
    }

    /** What [start] and [settle] left: the interceptors or a wait for a permit, the retry, or a decode off the main thread. */
    @PublishedApi
    internal suspend fun finish() {
        result =
            when (stage) {
                S_TRIED -> withContext(workOf(settings.dispatcher)) { answer() }
                S_RETRY -> attempts()
                else -> if (bound === this) attempts() else bound.run()
            }
    }

    /** The call's answer; the exchange goes back to its pool. */
    @PublishedApi
    internal fun take(): Outcome<Any> {
        val answered = result
        result = NO_RESULT
        recycle()
        return answered.outcome()
    }

    /**
     * Runs the call through the client's interceptors and, for a 2xx, hands its content to [each] piece by piece as it
     * arrives, without a copy: a piece is valid only inside [each] and is released when [each] returns or throws, so a
     * slow [each] is the backpressure (the connection holds no more than its bound; on HTTP/2 the stream's window).
     * Answers `Ok` once the content was read whole, or the [End] that cut it. What [each]
     * throws is rethrown unchanged, as from `Flow.collect`, every piece released and the connection ended when content
     * was left unread. Any other status is a failure with its body, as for [receive].
     *
     * [each] runs on the caller's dispatcher, or off the main thread (see [HttpSettings.dispatcher]) when the caller is on
     * one. Once a piece may have reached [each], the call is no longer replay-safe: an interceptor does not send it again.
     */
    @Suppress("UNCHECKED_CAST")
    public suspend fun receiveEach(each: FlowCollector<ReadBuffer>): Outcome<Unit> {
        handler = each
        prepare(Bodies.Discard)
        val result = streamedAttempts()
        recycle()
        return result.outcome() as Outcome<Unit>
    }

    /**
     * As `receiveEach(each)`, with the pieces delivered where [delivery] says: [PieceDelivery.CallerDispatcher] is
     * `receiveEach(each)` itself; [PieceDelivery.ConnectionThread] runs its handler on the connection's thread as each
     * piece is read, and resumes this call once, when the content ends (see its rules: it must not block).
     */
    @Suppress("UNCHECKED_CAST")
    public suspend fun receiveEach(delivery: PieceDelivery): Outcome<Unit> =
        when (delivery) {
            is PieceDelivery.CallerDispatcher -> receiveEach(delivery.each)
            is PieceDelivery.ConnectionThread -> {
                handler = OnLane
                onLane = delivery.each
                prepare(Bodies.Discard)
                val result = streamedAttempts()
                recycle()
                result.outcome() as Outcome<Unit>
            }
        }

    /** The attempts of a streamed call: when its handler threw, the exchange is pooled again before the throw goes on. */
    @Suppress("NOTHING_TO_INLINE")
    private suspend inline fun streamedAttempts(): CallResult<Any> =
        try {
            tries = 0
            if (bound === this) attempts() else bound.run()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            // Not when it left content unread: the lane may still call it ([recycle] keeps it out of the pool then).
            recycle()
            throw e
        }

    private fun prepare(decoder: BodyDecoder<*>) {
        this.decoder = decoder
        for (step in http.steps) step.apply(fields, this)
        // The previous call's head again when it asked for the same: a client polling one resource builds no head.
        val last = head
        val text: CharSequence = if (target.isEmpty()) "/" else target
        if (last.fields === fields && last.method == route.method && last.target.text.contentEquals(text)) return
        head = RequestHead(route.method, RequestTarget(text.toString()), HttpVersion.Http11, fields)
    }

    // ── Attempt ──────────────────────────────────────────────────────────────────────────────────────────────────

    /** Sent again whatever the method when the server did not act on it; when replay-safe if it may have, or never heard. */
    override fun repeat(why: Failure): Repeat =
        when (why) {
            is NotProcessed -> Repeat.Always
            is Unavailable -> Repeat.WhenSafe
            is End.ByUs -> Repeat.Never
            is End.ByPeer, is End.Broke -> Repeat.WhenSafe
            is Rejected -> Repeat.Never
        }

    /** One try through the interceptors: once more on a fresh connection when a reused one failed in a way that allows it. */
    override suspend fun run(): CallResult<Any> {
        tries = 0
        return attempts()
    }

    /**
     * The attempts, inlined into the one frame that runs them ([finish]'s or [receiveEach]'s, or [run]'s under interceptors): taking a
     * connection and answering suspend only when they must wait (a permit, a decode moved off a main thread), so a call
     * on an idle pooled connection suspends once, for its response.
     */
    @Suppress("NOTHING_TO_INLINE")
    private suspend inline fun attempts(): CallResult<Any> {
        // Only `this` is live across the suspension for the response, so the frame holding it stays small.
        while (true) {
            var got = pool.tryAcquire(this, tries != 0)
            if (got == Pool.WAIT) got = pool.acquire(this, tries != 0)
            if (got != Pool.GOT) return refused(got)
            if (place()) {
                try {
                    suspendCancellableCoroutine(::submit)
                } catch (e: CancellationException) {
                    // Cancelled as a streamed 2xx resumed it: no handler takes the pieces the lane goes on offering.
                    if (streaming == ON_CALLER) leaveStream()
                    // Cancelled while the lane hands pieces to the handler: the lane may still call this exchange.
                    if (streaming == ON_LANE) abandoned = 1
                    throw e
                }
            }
            if (streaming == ON_LANE) return handledOnLane()
            // A streamed 2xx resumes at its head: the lane still writes the attempt's state, so only the stream is read.
            if (streaming == ON_CALLER) return if (onMain()) withContext(workOf(settings.dispatcher)) { streamed() } else streamed()
            if (retryFresh()) continue
            return if (onMain()) withContext(workOf(settings.dispatcher)) { answer() } else answer()
        }
    }

    private fun refused(got: Int): CallResult<Any> = CallResult.failed(if (got == Pool.BUSY) BUSY else CLOSED)

    /** Whether to try once more, on a fresh connection: the first try's reused connection failed in a way that allows it. */
    private fun retryFresh(): Boolean {
        if (tries != 0 || idleNanos == Pool.FRESH || !staleRetryAllowed()) return false
        releaseContent()
        tries = 1
        return true
    }

    /**
     * A reused connection failed before any response byte: the server closed it as the request went out. Sent again on
     * a fresh connection when provably nothing was sent, or when the call is replay-safe; never otherwise.
     */
    private fun staleRetryAllowed(): Boolean {
        if (outcome == O_NOT_PROCESSED) return true
        return outcome == O_ENDED && status == 0 && received == 0L && replay == ReplaySafety.Safe
    }

    /** Resets the attempt and reserves the lent connection's one place: false, the attempt not processed, when it could not. */
    private fun place(): Boolean {
        val c = conn
        if (c !is Conn) return false
        outcome = O_NONE
        end = End.WeFinished
        sent = 0
        offered = OFFER_NONE
        status = 0
        keepAlive = Pool.NO_KEEP_ALIVE
        hint = RetryHint.Unstated
        received = 0
        pieces = 0
        tooLarge = 0
        streaming = 0
        laneHandled = LaneHandled.Clean
        if (handler !== NoHandler && handler !== OnLane) stream.reset()
        if (hasContent != 0) content.position(contentFrom)
        val placed =
            c.session.reserve(this, full = { false }, ended = { false }) { s ->
                seq = s
                true
            }
        if (placed) return true
        outcome = O_NOT_PROCESSED
        pool.retire(c, lease).let { }
        return false
    }

    /** Waits for the place [place] reserved: on the lane, the response's end, a refused [run] or [ended] resumes [cont]. */
    @PublishedApi
    internal fun submit(cont: CancellableContinuation<Unit>) {
        waiter = cont
        handover.reset()
        cont.invokeOnCancellation(cancelled)
        val c = conn
        if (c is Conn) return c.session.submit(seq).let { }
        // Unreachable ([place] reserved on the lent connection; only [recycle], after the call, clears it): answered as
        // not processed rather than left waiting.
        outcome = O_NOT_PROCESSED
        handover.laneReleases().let { }
        cont.resume(Unit)
    }

    // ── Op: on the lane ──────────────────────────────────────────────────────────────────────────────────────────

    override fun run(now: Nanos) {
        val c = conn
        if (c !is Conn) return
        val begun = c.machine.send(head, if (hasContent != 0) wire else RequestContent.None, wire)
        if (begun == Begun.Started) {
            sent = 1
            return
        }
        // The connection is closing: nothing of this request was written.
        outcome = O_NOT_PROCESSED
        if (handover.laneReleases()) releaseContent()
        val l = lease
        val w = waiter
        val place = c.session.settle(seq, DONE)
        pool.retire(c, l).let { }
        if (place == Settle.Settled) w.resume(Unit)
    }

    /** Nothing: whoever settles the place resumes the caller, once the connection is back in the pool or retired. */
    override fun settled(outcome: Settlement) {}

    override fun ended(end: Failure) {
        // The session ended before the machine took the request (a dial that failed, a link that closed first).
        if (outcome == O_NONE) outcome = if (sent == 0) O_NOT_PROCESSED else O_ENDED
        this.end = end
        if (handover.laneReleases()) releaseContent()
        waiter.resume(Unit)
    }

    // ── the response, on the lane ──────────────────────────────────────────────────────────────────────────────

    private fun onHead(response: ReceivedResponse) {
        val code = response.status.code
        if (code < 200) return
        status = code
        keepAlive = keepAliveTimeout(response.fields)
        if (response.status.asksLater) hint = retryAfter(response.fields)
        if (handler === NoHandler || Status(code).statusClass != StatusClass.Successful) return
        if (handler === OnLane) {
            // The pieces go to the handler here, as they come; the caller is resumed when the content ends.
            replay = ReplaySafety.Unsafe
            streaming = ON_LANE
            return
        }
        // A caller that left before its head streams nothing: its pieces are released as they come.
        if (handover.laneReleases()) return
        // A streamed 2xx: the caller takes the content from here, as it comes.
        streaming = ON_CALLER
        val w = waiter
        waiter = NoWaiter
        w.resume(Unit)
    }

    private fun onPiece(content: Kept) {
        val n = content.bytes.remaining()
        if (streaming == ON_LANE) return handOnLane(content, n)
        if (streaming != 0) {
            received += n
            return stream.offer(content)
        }
        // The caller left before the hand-over: nothing more is kept for it.
        if (tooLarge != 0 || handover.isLeft) return content.release()
        if (received + n > maxContent) {
            tooLarge = 1
            releaseHeld()
            return content.release()
        }
        received += n
        when (pieces) {
            0 -> {
                pool.pause(Pool.BEFORE_HOLD)
                held = content
            }
            1 -> {
                ensureAssembled(received.toInt())
                assembled.write(held.bytes)
                releaseHeld()
                assembled.write(content.bytes)
                content.release()
            }
            else -> {
                ensureAssembled(received.toInt())
                assembled.write(content.bytes)
                content.release()
            }
        }
        pieces++
        // It left as the piece was stored: the lane releases what it holds.
        if (handover.isLeft) releaseContent()
    }

    /** A piece of a call handled on the lane, to its handler; once it threw (or the caller left), released unread. */
    private fun handOnLane(
        content: Kept,
        n: Int,
    ) {
        received += n
        if (laneHandled !== LaneHandled.Clean || handover.isLeft) return content.release()
        try {
            onLane.piece(content.bytes)
        } catch (e: Throwable) {
            laneHandled = LaneHandled.Threw(e)
            // The caller rethrows it now and ends the connection; the rest of the content is released as it comes.
            val w = waiter
            waiter = NoWaiter
            w.resume(Unit)
        } finally {
            content.release()
        }
    }

    private fun onResponseEnded(end: End) {
        this.end = end
        val c = conn
        if (c !is Conn) return
        val l = lease
        val complete = end == End.PeerFinished && status != 0
        outcome = if (complete) O_ANSWERED else O_ENDED
        val reusable = complete && tooLarge == 0 && c.machine.readiness() == Begun.Started
        val keep = keepAlive
        pool.pause(Pool.BEFORE_SETTLE)
        val to = streaming
        // The content is the caller's from here, or, when it already left, the lane's to release.
        if (to != ON_CALLER && handover.laneReleases()) releaseContent()
        val w = waiter
        // Free the place first, so the connection is lent only once it can take the next exchange.
        val place = c.session.settle(seq, DONE)
        // Then the pool, and the caller last: its next call finds this connection idle, and it may pool this exchange.
        pool.giveBack(c, l, reusable, keep, if (place == Settle.Settled) w else NoWaiter)
        if (to == ON_CALLER) stream.end(end)
    }

    // ── the request content, on the lane ──────────────────────────────────────────────────────────────────────────────

    private fun writeContent(out: ContentOutlet) {
        if (offered == OFFER_NONE) {
            if (out.piece(content) != Put.Taken) return
            offered = OFFER_PIECE
        }
        if (offered == OFFER_PIECE && out.finish(Fields.Empty) == Put.Taken) offered = OFFER_DONE
    }

    // ── the caller, after the attempt ─────────────────────────────────────────────────────────────────────────────

    /** A request nothing of which was sent: what the dial said when no link was made, else that it was not acted on. */
    private fun notProcessed(): Failure {
        if (pool.isClosed) return CLOSED
        return when (val e = end) {
            is End -> NOT_PROCESSED
            is Unavailable, is Rejected -> e
        }
    }

    /** A request cut by [end]: that end. One this side ended to retire the connection is no choice of the caller's: lost. */
    private fun interrupted(end: Failure): End {
        if (pool.isClosed) return CLOSED
        val e = end.asEnd()
        return if (e is End.ByUs) LOST else e
    }

    /** What [content] from [from] to its limit holds, as far as the client's evidence limits keep it. */
    private fun evidence(
        content: ReadBuffer,
        from: Int,
    ): Evidence {
        val n = content.limit() - from
        return http.core.evidence.capture(n.toLong(), n) { content[from + it] }
    }

    private fun answer(): CallResult<Any> {
        try {
            when (outcome) {
                O_NOT_PROCESSED -> return CallResult.failed(notProcessed())
                O_ENDED -> return CallResult.failed(interrupted(end))
            }
            if (tooLarge != 0) return CallResult.failed(ContentTooLarge(maxContent))
            val s = Status(status)
            if (s.statusClass != StatusClass.Successful) {
                val view = contentView()
                val body = evidence(view, view.position())
                return CallResult.failed(if (s.asksLater) Later(s, hint, body) else Refused(s, body))
            }
            val d = decoder
            val view = contentView()
            val from = view.position()
            return try {
                CallResult.ok(d.decode(view, buffers))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                CallResult.failed(Undecodable(e.toString(), evidence(view, from)))
            }
        } finally {
            releaseContent()
        }
    }

    /**
     * A streamed 2xx, on the caller: the content to [handler] until it ends. Reads only what the lane does not write
     * any more ([seq], [conn], [lease], [idleNanos]) and the stream.
     */
    private suspend fun streamed(): CallResult<Any> {
        replay = ReplaySafety.Unsafe
        val end =
            try {
                stream.receiveEach(handler)
            } catch (e: CancellationException) {
                leaveStream()
                throw e
            } catch (e: Throwable) {
                leaveStream()
                throw e
            }
        return if (end == End.PeerFinished) CallResult.ok(Unit) else CallResult.failed(interrupted(end))
    }

    /** A call handled on the lane, resumed: what the handler threw, or how the content ended. */
    private fun handledOnLane(): CallResult<Any> {
        val handled = laneHandled
        if (handled is LaneHandled.Threw) {
            // The lane may still hand this exchange pieces until the link ends: it is not pooled again.
            abandoned = 1
            abandon()
            throw handled.error
        }
        return if (end == End.PeerFinished) CallResult.ok(Unit) else CallResult.failed(interrupted(end))
    }

    /** The caller left a streamed content (it threw, or was cancelled): what was held is released, the exchange ended. */
    private fun leaveStream() {
        stream.close()
        if (stream.isEnded) return
        // The lane may still hand this exchange pieces until the link ends: it is not pooled again.
        abandoned = 1
        abandon()
    }

    private fun contentView(): ReadBuffer =
        when (pieces) {
            0 -> ReadBuffer.EMPTY_BUFFER
            1 -> held.bytes
            else -> {
                assembled.position(0)
                assembled.setLimit(received.toInt())
                assembled
            }
        }

    private fun releaseContent() {
        releaseHeld()
        pieces = 0
        if (assembled.capacity > 0) {
            assembled.position(0)
            assembled.setLimit(assembled.capacity)
        }
    }

    private fun releaseHeld() {
        val h = held
        if (h !== NoKept) {
            held = NoKept
            h.release()
        }
    }

    private fun ensureAssembled(size: Int) {
        val a = assembled
        if (a.capacity >= size) return
        val grown = buffers.allocate(maxOf(size, a.capacity * 2, MIN_ASSEMBLED))
        if (a.capacity > 0) {
            a.setLimit(a.position())
            a.position(0)
            grown.write(a)
        }
        assembled = grown
    }

    /** The caller left while the attempt was in flight: the place is abandoned and the connection ended. */
    private fun abandon() {
        val c = conn
        if (c !is Conn) return
        c.session.abandon(seq).let { }
        pool.retire(c, lease).let { }
        // Released here only once the lane handed it over; before that, the lane releases it.
        if (handover.callerReleases()) releaseHeld()
    }

    internal fun lent(
        conn: Conn,
        lease: Long,
        idleFor: Long,
    ) {
        this.conn = conn
        this.lease = lease
        idleNanos = idleFor
    }

    private fun recycle() {
        // A left stream's lane may still call it: it keeps its state and is never pooled again.
        if (abandoned != 0) return
        conn = Slot.Vacant
        waiter = NoWaiter
        content = ReadBuffer.EMPTY_BUFFER
        decoder = Bodies.Discard
        handler = NoHandler
        onLane = NoPieceHandler
        claimed.store(0)
    }

    override fun toString(): String = "Exchange(${route.method} $target, outcome=$outcome, status=$status)"

    private suspend inline fun <R> offMain(crossinline block: () -> R): R =
        if (onMain()) withContext(workOf(settings.dispatcher)) { block() } else block()

    @Suppress("NOTHING_TO_INLINE")
    private suspend inline fun onMain(): Boolean = isMain(currentCoroutineContext())

    private fun isMain(context: CoroutineContext): Boolean = context[ContinuationInterceptor] is MainCoroutineDispatcher

    private companion object {
        /** Nothing was tried yet. */
        const val S_WHOLE = 0

        /** The first attempt ended. */
        const val S_TRIED = 1

        /** It ended on a stale connection: a fresh one is next. */
        const val S_RETRY = 2
        val NO_RESULT: CallResult<Any> = CallResult.ok(Unit)
        const val O_NONE = 0
        const val O_NOT_PROCESSED = 1
        const val O_ENDED = 2
        const val O_ANSWERED = 3

        const val OFFER_NONE = 0
        const val OFFER_PIECE = 1
        const val OFFER_DONE = 2

        const val MIN_ASSEMBLED = 4096

        /** [streaming]: a streamed 2xx whose pieces go to the caller, or to the handler on the lane. */
        const val ON_CALLER = 1
        const val ON_LANE = 2
        val DONE = Settlement(0)
        val BUSY = Busy(HttpBusy.Connections)
        val CLOSED = End.WeClosed(EndCode.None)
        val LOST = End.Lost(LossKind.Other)
        val NOT_PROCESSED = NotProcessed(EndCode.None)
        val NoRoute = Route(com.ditchoom.http.Method.Get, ReplaySafety.Safe)
        val NoHead = RequestHead(com.ditchoom.http.Method.Get, RequestTarget.Root, HttpVersion.Http11, Fields.Empty)
    }
}

/** Nobody waits on the exchange: what [Exchange]'s waiter is between attempts. */
internal object NoWaiter : Continuation<Unit> {
    override val context: CoroutineContext get() = EmptyCoroutineContext

    override fun resumeWith(result: Result<Unit>) = Unit
}

/** No handler: a decoded call. */
private object NoHandler : FlowCollector<ReadBuffer> {
    override suspend fun emit(value: ReadBuffer) = Unit
}

/** A call handled on the lane: the mark its [Exchange] carries as its handler. */
private object OnLane : FlowCollector<ReadBuffer> {
    override suspend fun emit(value: ReadBuffer) = Unit
}

/** No handler on the lane. */
private object NoPieceHandler : PieceHandler {
    override fun piece(bytes: ReadBuffer) = Unit
}

/** What a handler on the lane did with a call's pieces. */
private sealed interface LaneHandled {
    /** Took every piece it was given. */
    object Clean : LaneHandled

    /** Threw [error]: the caller rethrows it. */
    class Threw(
        val error: Throwable,
    ) : LaneHandled
}

/** No piece held. */
private object NoKept : Kept {
    override val bytes: ReadBuffer get() = ReadBuffer.EMPTY_BUFFER

    override fun release() = Unit
}

/** The server's `Keep-Alive: timeout=N` in nanoseconds, or [Pool.NO_KEEP_ALIVE]. */
internal fun keepAliveTimeout(fields: Fields): Long {
    for (i in 0 until fields.size) {
        if (!fields.name(i).text.equals(FieldNames.KeepAlive.text, ignoreCase = true)) continue
        return fields.valueBytes(i) { b, from, to -> timeoutParam(b, from, to) }
    }
    return Pool.NO_KEEP_ALIVE
}

/** The server's `Retry-After` in seconds; [RetryHint.Unstated] when absent or a date. */
internal fun retryAfter(fields: Fields): RetryHint {
    for (i in 0 until fields.size) {
        if (!fields.name(i).text.equals("retry-after", ignoreCase = true)) continue
        return fields.valueBytes(i) { b, from, to ->
            var delay = 0L
            var at = from
            while (at < to && at - from < MAX_DELAY_DIGITS && b[at].toInt() in '0'.code..'9'.code) {
                delay = delay * 10 + (b[at] - '0'.code)
                at++
            }
            if (at == from || at != to) RetryHint.Unstated else RetryHint.After(delay.seconds)
        }
    }
    return RetryHint.Unstated
}

private const val MAX_DELAY_DIGITS = 9

private fun timeoutParam(
    b: ReadBuffer,
    from: Int,
    to: Int,
): Long {
    val key = "timeout="
    var i = from
    while (i <= to - key.length) {
        var match = true
        for (k in key.indices) {
            val c = b[i + k].toInt() or 0x20
            if (c != key[k].code) {
                match = false
                break
            }
        }
        if (match && (i == from || b[i - 1].toInt().toChar().let { it == ' ' || it == ',' || it == '\t' })) {
            var j = i + key.length
            var seconds = 0L
            var digits = 0
            while (j < to && b[j].toInt() in '0'.code..'9'.code && digits < 9) {
                seconds = seconds * 10 + (b[j] - '0'.code.toByte())
                digits++
                j++
            }
            return if (digits == 0) Pool.NO_KEEP_ALIVE else seconds * 1_000_000_000L
        }
        i++
    }
    return Pool.NO_KEEP_ALIVE
}
