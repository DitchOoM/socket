@file:OptIn(com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.http.client

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.FieldList
import com.ditchoom.http.FieldNames
import com.ditchoom.http.Method
import com.ditchoom.http.NotProcessed
import com.ditchoom.http.Origin
import com.ditchoom.http.RedirectChain
import com.ditchoom.http.RedirectFollower
import com.ditchoom.http.RedirectHop
import com.ditchoom.http.RedirectReply
import com.ditchoom.http.RedirectRequest
import com.ditchoom.http.Redirects
import com.ditchoom.http.Refused
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.Status
import com.ditchoom.http.Versions
import com.ditchoom.http.api.HttpResult
import com.ditchoom.http.api.HttpResultOr
import com.ditchoom.http.api.WithHead
import com.ditchoom.http.h2.H2Code
import com.ditchoom.http.valueBytes
import com.ditchoom.io.keptMemory
import com.ditchoom.outcome.Busy
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.Rejected
import com.ditchoom.outcome.Unavailable
import com.ditchoom.outcome.WireCode
import com.ditchoom.sansio.FieldName
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.TransferTotal
import com.ditchoom.sansio.after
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
import kotlinx.coroutines.MainCoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration.Companion.seconds

/**
 * One call of a generated method, staged: the request target and fields ([path], [segment], [query], [header]), the
 * content ([body]), then [receive] (the content decoded whole) or [receiveEach] (the content streamed to a handler),
 * which run the call through the client's interceptors and answer. Pooled by its [Http] and valid from [Http.begin]
 * until that call returns; generated code is its only caller.
 *
 * It is also the call's [CallInfo] and terminal [Attempt]: one object per call in flight, reused, so a call allocates
 * only what its values need (the target text, the head, the decoded value). A connection never reaches it: the lane
 * answers one attempt's reception, and a late answer reaches no other attempt.
 */
@ExperimentalHttpApi
@HttpBindingApi
public class Exchange internal constructor(
    private var http: Caller,
) : CallInfo,
    Attempt<Any> {
    private val core = http.core
    private val state = core.state
    private val settings = core.settings
    private val buffers = core.buffers
    private val maxContent = settings.maxContentBytes.inWholeBytes
    private var bound = http.interceptors.wrap(this, this)
    private val life = CallLife()

    // ── the call ─────────────────────────────────────────────────────────────────────────────────────────────────
    private val draft = RequestDraft(buffers)
    private val journey = RedirectJourney(core.sites, buffers)
    private val answers = AnswerReader(state, core.evidence, buffers, maxContent)
    private var decoder: BodyDecoder<Any> = Bodies.Discard

    /** Where a 2xx's content goes. */
    private var delivery: Delivery = Delivery.Decoded
    private val toCaller = Delivery.ToCaller()
    private val onConnection = Delivery.OnConnection()

    override var id: CallId = CallId(0)
        private set
    override val replay: ReplaySafety get() = draft.replay
    override val resume: Resume get() = Resume.FromStart

    /** Which versions may carry the call, and whether it follows redirects. */
    internal var versions: Versions = settings.versions
        private set
    private var redirects: Redirects = settings.redirects
    private var tracking: CallProgress = CallProgress.Off

    // ── the attempts, on the caller ──────────────────────────────────────────────────────────────────────────────

    /** The connection lent to this call. */
    internal val lease = Lease()

    /** The attempt under way, or the last one: what the connection's lane writes and the caller reads once resumed. */
    private var reception = newReception()

    /** What the last attempt of this call came to: every question about it is asked here, never of the [reception], which may hold an earlier call's. */
    private var last: HopEnd = HopEnd.NotMade
        set(value) {
            field = value
            if (value is HopEnd.MayBeActedOn) acted = true
        }

    /** Whether a server may have acted on any attempt of this call: it is then never called not sent. */
    private var acted = false

    /** Whether the hop had its one retry on another connection: a field, not a frame's local. */
    private var retried = false

    /** How far a call that is read whole is without a frame of its own. */
    private var stage: Stage = Stage.Whole
    private var result: CallResult<Any> = NO_RESULT

    /** What the last run through the interceptors came to. */
    private var ran: CallResult<Any> = GAVE_UP

    /** The status an interceptor named when it answered without the network ([answered]); 0 when none did. */
    @PublishedApi internal var answeredStatus: Int = 0

    private sealed interface Stage {
        /** Nothing was tried yet. */
        object Whole : Stage

        /** The first attempt ended. */
        object Tried : Stage

        /** It ended on a stale connection: a fresh one is next. */
        object Retry : Stage

        /** Its answer is a redirect the call may follow. */
        object Redirected : Stage
    }

    internal fun claim(): Boolean = life.claim()

    /** Another call may have it from here. */
    internal fun free() = life.free()

    /** Not used again: its memory goes back. By whoever [claim]ed it. */
    internal fun dispose() {
        reception.discard()
        draft.release()
    }

    internal fun begin(
        by: Caller,
        route: Route,
        id: Long,
        to: Origin,
    ) {
        if (by !== http) {
            http = by
            bound = by.interceptors.wrap(this, this)
        }
        this.id = CallId(id)
        journey.begin(to)
        draft.begin(route, journey.site.authority)
        versions = settings.versions
        redirects = settings.redirects
        tracking = CallProgress.Off
        last = HopEnd.NotMade
        acted = false
        answeredStatus = 0
        answers.rest()
    }

    /** What the call's own request says over the client's settings. */
    internal fun asks(
        versions: Versions,
        redirects: Redirects,
        tracking: CallProgress,
    ) {
        this.versions = versions
        this.redirects = redirects
        this.tracking = tracking
    }

    /** The request's content is written while the call runs, through [flow], typed [contentType]. */
    internal fun streams(
        flow: Outflow,
        contentType: String,
    ) {
        draft.writes(flow, contentType)
        tracking.uploads(flow.total)
    }

    /** Appends [literal] to the target as it is: a path or query part checked when the API was processed. */
    public fun path(literal: String): Unit = draft.path(literal)

    /** Appends [value] as one percent-encoded path segment. */
    public fun segment(value: CharSequence): Unit = draft.segment(value)

    /** Appends [value] as a path segment: its decimal digits. */
    public fun segment(value: Long): Unit = draft.segment(value)

    /** Appends [value], already percent-encoded, to the path; `/` stays a separator. */
    public fun rawPath(value: CharSequence): Unit = draft.rawPath(value)

    /** Adds the query parameter [name]=[value], both percent-encoded. */
    public fun query(
        name: String,
        value: CharSequence,
    ): Unit = draft.query(name, value)

    /** Adds the query parameter [name]=[value] in decimal. */
    public fun query(
        name: String,
        value: Long,
    ): Unit = draft.query(name, value)

    /**
     * Adds the field [name]: [value]. `Idempotency-Key` makes the call replay-safe.
     *
     * @throws com.ditchoom.http.InvalidSyntax when [value] is not a field value.
     * @throws FieldReserved when [name] is one the connection writes itself.
     */
    public fun header(
        name: FieldName,
        value: CharSequence,
    ): Unit = draft.header(name, value)

    /** Adds the field [name] with [value] in decimal. */
    public fun header(
        name: FieldName,
        value: Long,
    ): Unit = draft.header(name, value)

    /** The request's content: [value] written by [encoder], now (off a main thread), and kept for a retry. */
    public suspend fun <B> body(
        encoder: BodyEncoder<B>,
        value: B,
    ) {
        val memory = EncoderMemory(buffers)
        val bytes = offMain { encoder.encode(value, memory) }
        draft.sends(bytes, memory.origin(bytes), encoder.contentType)
        tracking.uploads(TransferTotal.Known(bytes.remaining().bytes))
    }

    /**
     * Runs the call through the client's interceptors and answers: the content decoded by [decoder] for a 2xx, else
     * why not. A response with no length is whole when the server closes (see [Http]). The exchange goes back to its pool
     * when this returns, and is dropped when the caller is cancelled.
     */
    @Suppress("UNCHECKED_CAST")
    public suspend inline fun <T : Any> read(decoder: BodyDecoder<T>): Outcome<T> {
        // Inlined: a suspend function that answers an Outcome is never a tail call on the JVM, so the generated method
        // has a frame, and the wait for the response is in that one.
        if (start(decoder)) suspendCancellableCoroutine { submit(it) }
        if (!settle(currentCoroutineContext())) finish()
        return take() as Outcome<T>
    }

    /**
     * [read], answered as an [HttpResult]: the exact status of a success, every other status as its case with the response's head
     * and the start of its content, content that does not decode as `Unreadable` (a copy of up to [unreadableCapBytes] bytes), a
     * request that never left as `NotSent` and one that left without a usable response as `NoResponse`. Never throws for the
     * network; a cancelled caller still gets its `CancellationException`.
     */
    public suspend inline fun <T : Any> readResult(
        decoder: BodyDecoder<T>,
        unreadableCapBytes: Int = HttpResult.Unreadable.DEFAULT_CAP_BYTES,
    ): HttpResult<T> {
        asResult(unreadableCapBytes)
        if (start(decoder)) suspendCancellableCoroutine { submit(it) }
        if (!settle(currentCoroutineContext())) finish()
        return resulted(false, emptyMap()) as HttpResult<T>
    }

    /**
     * [readResult] for a call with its own error type: a status [declared] names (code to [DeclaredStatus]) comes back as
     * [HttpResultOr.Refused], its content read when the case has a decoder; content that does not decode is `Unreadable`.
     */
    public suspend inline fun <T : Any, E : Any> readResultOr(
        decoder: BodyDecoder<T>,
        declared: Map<Int, DeclaredStatus<E>>,
        unreadableCapBytes: Int = HttpResult.Unreadable.DEFAULT_CAP_BYTES,
    ): HttpResultOr<T, E> {
        asResult(unreadableCapBytes)
        declares(declared)
        if (start(decoder)) suspendCancellableCoroutine { submit(it) }
        if (!settle(currentCoroutineContext())) finish()
        return resulted(false, declared) as HttpResultOr<T, E>
    }

    /** [readResult] whose success also holds the response's head. */
    public suspend inline fun <T : Any> readResultWithHead(
        decoder: BodyDecoder<T>,
        unreadableCapBytes: Int = HttpResult.Unreadable.DEFAULT_CAP_BYTES,
    ): HttpResult<WithHead<T>> {
        asResult(unreadableCapBytes)
        asksHead()
        if (start(decoder)) suspendCancellableCoroutine { submit(it) }
        if (!settle(currentCoroutineContext())) finish()
        return resulted(true, emptyMap()) as HttpResult<WithHead<T>>
    }

    /** [readResultOr] whose success also holds the response's head. */
    public suspend inline fun <T : Any, E : Any> readResultOrWithHead(
        decoder: BodyDecoder<T>,
        declared: Map<Int, DeclaredStatus<E>>,
        unreadableCapBytes: Int = HttpResult.Unreadable.DEFAULT_CAP_BYTES,
    ): HttpResultOr<WithHead<T>, E> {
        asResult(unreadableCapBytes)
        asksHead()
        declares(declared)
        if (start(decoder)) suspendCancellableCoroutine { submit(it) }
        if (!settle(currentCoroutineContext())) finish()
        return resulted(true, declared) as HttpResultOr<WithHead<T>, E>
    }

    /**
     * Runs the call and lends a 2xx to [read], which reads its content in place as it comes ([HttpResponse.body]) and answers the call's value;
     * any other answer is its own case, and [read] does not run. However [read] is left (a value, a throw, a cancel, a `return` from the
     * function around the call) the connection goes back: used again when the content was read to its end, or nearly.
     */
    @com.ditchoom.io.ExperimentalIoApi
    public suspend inline fun <T> readLent(read: HttpResponse.() -> T): HttpResult<T> = openLent().reading(read)

    @PublishedApi
    internal suspend fun openLent(): OpenedCall {
        // The response says how far it is.
        if (tracking === CallProgress.Off) tracking = CallTracking.Default.counted()
        return opened(Writing.Not)
    }

    /** Runs the call to its answer's head; [writing] ends with it. */
    internal suspend fun opened(writing: Writing): OpenedCall {
        val lent =
            try {
                lend()
            } catch (e: Throwable) {
                writing.end()
                throw e
            }
        return when (lent) {
            is Lent.Open -> OpenedCall.Reading(LentResponse(this, lent.content, writing, tracking))
            is Lent.Answered -> {
                writing.end()
                OpenedCall.Over(lent.result)
            }
        }
    }

    /** The call is read as a result: what a failure keeps of its content, and that a success cut short has its head. */
    @PublishedApi
    internal fun asResult(cap: Int): Unit = answers.asResult(cap)

    /** The statuses the call's own error type names, and how each is read. */
    @PublishedApi
    internal fun declares(statuses: Map<Int, DeclaredStatus<Any>>) {
        answers.declared = statuses
    }

    /** The next answer keeps its head's fields even when it succeeds: the call's result holds its head. */
    @PublishedApi
    internal fun asksHead() {
        answers.headWanted = HeadWanted.Always
    }

    /** What the finished call came to, as the result; takes the call's outcome. */
    @PublishedApi
    internal fun resulted(
        withHead: Boolean,
        declared: Map<Int, DeclaredStatus<Any>>,
    ): Any {
        val named = answeredStatus
        // What an interceptor named for its own answer wins over the status of an attempt it did not use.
        val status = if (named != 0) named else answeredWith()
        val sent = acted
        val succeeded = result is CallResult.Ok<*>
        if (status == 0) return unansweredResultOf(take(), sent)
        if (status in 200..299 && !withHead && succeeded) return plainSuccessOf(take(), status)
        if (named == 0 && status in 200..299 && last === HopEnd.Cut && !succeeded && reception.tooLarge == 0) {
            return answers.incomplete(reception).also { take().let { } }
        }
        // The head is read from the attempt, which take() gives back to its pool.
        val head = if (named != 0) namedHead(named) else answers.headOf(reception)
        val read = answers.declaredValue
        val chain = journey.chain
        return httpResultOf(take(), head, withHead, declared, read, chain)
    }

    /** The status of the last attempt when a final head came, whole or cut after it; 0 when none did. */
    private fun answeredWith(): Int = if (last === HopEnd.Answered || last === HopEnd.Cut) reception.status else 0

    internal fun incomplete(): HttpResult<Nothing> = answers.incomplete(reception)

    /** The first attempt sent without waiting: false when there is nothing to wait for yet. */
    @PublishedApi
    internal fun start(decoder: BodyDecoder<*>): Boolean {
        prepare(decoder)
        retried = false
        stage = Stage.Whole
        if (bound !== this || core.stages.isNotEmpty() || journey.site.tryAcquire(this, false) !== Acquired.Got) return false
        stage = Stage.Tried
        return place()
    }

    /** The first attempt's answer, when it is this call's and [context] may decode it; false leaves it to [finish]. */
    @PublishedApi
    internal fun settle(context: CoroutineContext): Boolean {
        if (stage === Stage.Whole) return false
        last = HopEnd.of(reception)
        if (retryFresh()) {
            stage = Stage.Retry
            return false
        }
        if (leadsOn()) {
            stage = Stage.Redirected
            return false
        }
        if (isMain(context)) return false
        result = answers.read(reception, decoder)
        return true
    }

    /** What [start] and [settle] left: the interceptors or a wait for a permit, the retry, or a decode off the main thread. */
    @PublishedApi
    internal suspend fun finish() {
        result =
            when (stage) {
                Stage.Tried -> answerOffMain()
                Stage.Retry -> attempts()
                Stage.Redirected -> redirected()
                Stage.Whole -> if (bound === this) attempts() else bound.run()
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
     * Answers `Ok` once the content was read whole, or the [End] that cut it; content with no length is whole when the
     * server closes (see [Http]). What [each] throws is rethrown unchanged, as from `Flow.collect`, every piece released
     * and the connection ended when content was left unread. Any other status is a failure with its body, as for [receive].
     *
     * [each] runs on the caller's dispatcher, or off the main thread (see [HttpSettings.dispatcher]) when the caller is on
     * one. Once a piece may have reached [each], the call is no longer replay-safe: an interceptor does not send it again.
     */
    public suspend fun readEach(each: FlowCollector<ReadBuffer>): Outcome<Unit> {
        toCaller.each = each
        delivery = toCaller
        return streamedCall()
    }

    /**
     * As `receiveEach(each)`, with the pieces delivered where [delivery] says: [PieceDelivery.CallerDispatcher] is
     * `receiveEach(each)` itself; [PieceDelivery.ConnectionThread] runs its handler on the connection's thread as each
     * piece is read, and resumes this call once, when the content ends (see its rules: it must not block).
     */
    public suspend fun readEach(delivery: PieceDelivery): Outcome<Unit> =
        when (delivery) {
            is PieceDelivery.CallerDispatcher -> readEach(delivery.each)
            is PieceDelivery.ConnectionThread -> {
                onConnection.each = delivery.each
                this.delivery = onConnection
                streamedCall()
            }
        }

    // Inlined: a function that answers an Outcome is never a tail call on the JVM, so its frame would be a second one. No parameters nor
    // locals before the wait, here and in what it inlines: each would be kept in the caller's frame.
    @Suppress("UNCHECKED_CAST", "NOTHING_TO_INLINE")
    private suspend inline fun streamedCall(): Outcome<Unit> {
        prepare(Bodies.Discard)
        val result =
            try {
                retried = false
                if (bound === this) attempts() else bound.run()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                // Its handler threw: pooled again first, but not when it left content unread, which the lane may still call it with.
                recycle()
                throw e
            }
        recycle()
        return result.outcome() as Outcome<Unit>
    }

    private fun prepare(decoder: BodyDecoder<*>) {
        this.decoder = decoder
        draft.finish(http.steps, this)
        carry(reception, draft.content)
    }

    /** The next attempts of [to] are this call's, and send [content]. */
    private fun carry(
        to: Reception,
        content: RequestContent,
    ) {
        to.serve(delivery, tracking, redirects)
        to.carry(draft.head, content, answers.headWanted)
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

    /**
     * One try through the interceptors: once more on a fresh connection when a reused one failed in a way that allows it.
     *
     * @throws AttemptRunning when a run of this call is still under way: one call answers one response at a time.
     */
    override suspend fun run(): CallResult<Any> {
        if (!life.beginRun()) throw AttemptRunning()
        try {
            retried = false
            if (last !== HopEnd.NotMade) {
                // What an earlier run let go of a written content cannot be said again: its answer stands.
                if (!isRepeatable()) return ran
                giveUpBegun()
                again()
            }
            ran = GAVE_UP
            return attempts().also { ran = it }
        } finally {
            life.endRun()
        }
    }

    /** Another run is the call's own request again, wherever redirects had led the one before. */
    private fun again() {
        journey.restart()
        draft.restart()
        carry(if (reception.isReusable) reception else freshReception(), draft.content)
    }

    /** The run before may have begun a 2xx for the caller's block, or its lane may still begin one: that content is given up, and this run has its own. */
    private fun giveUpBegun() {
        val to = delivery
        if (to !is Delivery.ToBlock) return
        to.content.leave()
        if (last === HopEnd.Begun) leave()
        lendAnew()
    }

    /**
     * One hop, inlined into the one frame that runs it ([finish]'s or [readEach]'s, or [run]'s under interceptors): taking a
     * connection and answering suspend only when they must wait (a permit, a dial, a decode moved off a main thread), so a call
     * on an idle pooled connection suspends once, for its response. [last] says what the hop came to.
     */
    @Suppress("NOTHING_TO_INLINE")
    private suspend inline fun hop() {
        // Only `this` is live across the suspension for the response, so the frame holding it stays small.
        while (true) {
            var got = journey.site.tryAcquire(this, retried)
            if (got === Acquired.MustWait) got = journey.site.acquire(this, retried)
            if (got === Acquired.Forgotten) {
                journey.lookUpAgain()
                continue
            }
            if (got !== Acquired.Got) {
                last = HopEnd.NoConnection(whyNot(got))
                return
            }
            if (place()) {
                try {
                    suspendCancellableCoroutine(::submit)
                } catch (e: CancellationException) {
                    leave()
                    throw e
                }
            }
            last = HopEnd.of(reception)
            // A streamed 2xx resumes at its head: the lane still writes the attempt's state, so only the stream is read.
            if (last === HopEnd.Begun || !retryFresh()) return
        }
    }

    private fun whyNot(got: Acquired): Failure =
        when (got) {
            is Acquired.Refused -> got.why
            Acquired.Busy -> BUSY
            else -> state.refusal()
        }

    /** The call's hops, and its answer. Every send goes through the client's stages: with none, and no redirect, that is one [hop]. */
    @Suppress("NOTHING_TO_INLINE")
    private suspend inline fun attempts(): CallResult<Any> {
        if (core.stages.isNotEmpty()) return chained()
        hop()
        return if (leadsOn()) redirected() else answered()
    }

    @Suppress("NOTHING_TO_INLINE")
    private suspend inline fun answered(): CallResult<Any> {
        if (last is HopEnd.NoConnection) return notConnected()
        if (last !== HopEnd.Begun) return if (onMain()) answerOffMain() else answers.read(reception, decoder)
        return when (delivery) {
            is Delivery.OnConnection -> handledOnLane()
            is Delivery.ToCaller -> if (onMain()) withContext(workOf(settings.dispatcher)) { streamed() } else streamed()
            // The block reads it: that it came is the answer.
            is Delivery.ToBlock, Delivery.Decoded -> STREAMING
        }
    }

    private fun notConnected(): CallResult<Any> {
        val end = last
        return CallResult.failed(if (end is HopEnd.NoConnection) end.why else state.refusal())
    }

    // ── the chain above one hop ──────────────────────────────────────────────────────────────────────────────────

    /** Whether the last attempt's answer is a redirect this call may follow. */
    private fun leadsOn(): Boolean = redirects !== Redirects.Off && !journey.isUnderWay && leadsOn(answeredWith())

    /** The first answer was a redirect: the follower goes on from it. */
    private suspend fun redirected(): CallResult<Any> {
        val asked = journey.asked(draft)
        return arrived(follower().continueFrom(HopReply(this), asked))
    }

    /** The call with every hop, the first too, going through the stages. */
    private suspend fun chained(): CallResult<Any> = arrived(follower().send(journey.asked(draft)))

    /** The follower over this call's hops, each going through the client's stages. */
    private fun follower(): RedirectFollower {
        val hop = core.stages.foldRight(RedirectHop { send(it) }) { stage, next -> RedirectHop { stage.send(it, next) } }
        return RedirectFollower({ Outcome.ok(hop) }, buffers, core.dials.clock, redirects, core::withheld)
    }

    private suspend fun arrived(outcome: Outcome<RedirectReply>): CallResult<Any> =
        outcome.fold(
            { reply ->
                journey.arrived(reply)
                answered()
            },
            { why ->
                if (acted) journey.broke()
                CallResult.failed(why)
            },
        )

    /** One hop of [request], whichever origin it goes to: what the follower and the stages end in. */
    internal suspend fun send(request: RedirectRequest): Outcome<RedirectReply> {
        if (request.fields !== draft.fields) {
            journey.hop(request, draft)
            carry(if (reception.isReusable) reception else freshReception(), draft.content)
        }
        retried = false
        hop()
        return when (val end = last) {
            is HopEnd.NoConnection -> Outcome.failed(end.why)
            HopEnd.Answered, HopEnd.Cut, HopEnd.Begun -> Outcome.ok(HopReply(this))
            HopEnd.NotMade, HopEnd.NotProcessed, HopEnd.Unanswered, HopEnd.Left -> Outcome.failed(answers.unanswered(reception))
        }
    }

    /** The head of the answer a hop got, for the follower. */
    internal fun hopHead(): ResponseHead = answers.headOf(reception)

    internal fun releaseHop() {
        if (!life.hasLeft) reception.releaseContent()
    }

    /** Whether to try once more, on another connection: the first try's failed in a way that allows it. */
    private fun retryFresh(): Boolean {
        if (retried) return false
        val r = reception
        when {
            certainlyNotActedOn(r) -> Unit
            asksForAnotherConnection(r) -> Unit
            mayRepeat(r) -> core.resent(draft.head.method, r.end.asEnd())
            else -> return false
        }
        r.releaseContent()
        retried = true
        return true
    }

    /** The server provably did not act on the attempt, and another connection may carry it. A writer asked for its content cannot say it again. */
    private fun certainlyNotActedOn(r: Reception): Boolean {
        if (last !== HopEnd.NotProcessed) return false
        if (!isRepeatable()) return false
        // A connection of its own that never came up is the dial's failure, not a request to place again.
        return if (lease.on is SharedConnection) r.end is NotProcessed else lease.isReused && r.end is End
    }

    /**
     * The server would not serve the request on this connection, and so did not act on it: 421 (RFC 9110 section 15.5.20) wants another
     * connection, HTTP_1_1_REQUIRED (RFC 9113 section 7) one that speaks HTTP/1.1. The origin's shared connection takes no more calls.
     */
    private fun asksForAnotherConnection(r: Reception): Boolean {
        if (!isRepeatable()) return false
        val on = lease.on
        val misdirected = last === HopEnd.Answered && Status(r.status) == Status.MisdirectedRequest
        val end = r.end
        val code =
            when (end) {
                is End.PeerReset -> end.code
                is End.PeerClosed -> end.code
                else -> EndCode.None
            }
        val http11 = last === HopEnd.Unanswered && code == H2Code.Http11Required
        if (!misdirected && !http11) return false
        if (http11 && versions is Versions.Only) return false
        if (http11) journey.site.http11Only()
        if (on is SharedConnection) on.retire()
        return true
    }

    /** Whether the request's content can still be said whole. */
    private fun isRepeatable(): Boolean {
        val content = draft.content
        return content !is RequestContent.Written || content.outflow.isUntouched
    }

    /** The connection ended under a request it may have delivered, and the client may repeat this one all the same ([Resend]). */
    private fun mayRepeat(r: Reception): Boolean {
        if (r.outcome != Reception.O_ENDED || !lease.isReused || r.heard || draft.content is RequestContent.Written) return false
        if (!endedByConnection(r.end)) return false
        val method = draft.head.method
        return when (val may = core.resend) {
            Resending.ReplaySafe -> replay == ReplaySafety.Safe
            is Resending.As ->
                when (may.chosen) {
                    Resend.SafeMethods ->
                        draft.content === RequestContent.None && (method == Method.Get || method == Method.Head || method == Method.Options)
                    Resend.Never -> false
                }
        }
    }

    /** Whether [end] is the connection's, not a reset of this one stream (which has a code) nor this side's own. */
    private fun endedByConnection(end: Failure): Boolean = end !is End.ByUs && !(end is End.PeerReset && end.code is WireCode)

    /** Begins the attempt and takes the lent connection's one place: false, the attempt not processed, when it could not. */
    private fun place(): Boolean {
        val on = lease.on
        if (on !is Carrier) return false
        if (!reception.isReusable) carry(freshReception(), draft.content)
        val turn = reception.begin(id.raw, lease.token)
        if (on.place(reception, turn, lease.token)) return true
        reception.notPlaced()
        on.unplaced(lease.token)
        return false
    }

    /** The reception of an attempt after one the caller left. */
    private fun freshReception(): Reception {
        reception.discard()
        return newReception().also { reception = it }
    }

    private fun newReception(): Reception = Reception(state, buffers, maxContent) { leave() }

    /** Waits for the place [place] took: on the lane, the response's end, or the session's, resumes [cont]. */
    @PublishedApi
    internal fun submit(cont: CancellableContinuation<Unit>) {
        state.pause(Pool.BEFORE_SUBMIT)
        reception.submit(cont)
    }

    /** The caller left the attempt: the connection is ended, what was held is released, and this is not pooled again. */
    private fun leave() {
        val r = reception
        last = HopEnd.Left
        // Told by the cancel itself, and again where the wait was.
        if (r.isLeft) return
        r.owns(journey.giveUpFields())
        r.owns(draft.giveUpFields(goesOn = bound !== this))
        r.owns(draft.giveUpContent(goesOn = bound !== this))
        r.leave()
        if (delivery is Delivery.ToCaller) r.stream.close()
        // The handler on the lane may have had a piece.
        if (delivery is Delivery.OnConnection && r.mayHaveHandled) draft.replay = ReplaySafety.Unsafe
        abandon()
    }

    private fun abandon() {
        life.leave()
        core.exchanges.drop(this)
    }

    // ── the caller, after the attempt ─────────────────────────────────────────────────────────────────────────────

    /** The answer read off a main thread; cancelled before it began there, the content it was to read is released here. */
    private suspend fun answerOffMain(): CallResult<Any> =
        try {
            withContext(workOf(settings.dispatcher)) { answers.read(reception, decoder) }
        } catch (e: CancellationException) {
            reception.releaseContent()
            throw e
        }

    /** A streamed 2xx, on the caller: the content to its handler until it ends. Of the attempt it reads only the stream. */
    private suspend fun streamed(): CallResult<Any> {
        draft.replay = ReplaySafety.Unsafe
        val stream = reception.stream
        val end =
            try {
                stream.readEach(toCaller.each)
            } catch (e: Throwable) {
                // It left: a content read whole leaves the connection reusable; else what was held is released and it ends.
                stream.close()
                if (!stream.isEnded) leave()
                throw e
            }
        return if (end == End.PeerFinished) CallResult.ok(Unit) else CallResult.failed(answers.interrupted(end))
    }

    /** A call handled on the lane, resumed: what the handler threw, or how the content ended. */
    private fun handledOnLane(): CallResult<Any> {
        draft.replay = ReplaySafety.Unsafe
        val handled = reception.laneHandled
        if (handled is LaneHandled.Threw) {
            leave()
            throw handled.error
        }
        val end = reception.end
        return if (end == End.PeerFinished) CallResult.ok(Unit) else CallResult.failed(answers.interrupted(end))
    }

    // ── a 2xx lent to the caller's block ─────────────────────────────────────────────────────────────────────────

    /** Runs the call to its answer's head. A 2xx's content is [Lent.Open] for the block to read; any other answer is read, and its result. */
    internal suspend fun lend(): Lent {
        answers.asResult(settings.evidence.perFailureBytes)
        lendAnew()
        prepare(Bodies.Discard)
        retried = false
        try {
            result = if (bound === this) attempts() else bound.run()
        } catch (e: Throwable) {
            // An interceptor may throw over a response that had begun: nobody reads it.
            giveUpLent()
            throw e
        }
        val to = delivery
        if (last === HopEnd.Begun && result is CallResult.Ok<*> && to is Delivery.ToBlock) return Lent.Open(to.content)
        giveUpLent()
        return Lent.Answered(notLent())
    }

    private fun lendAnew() {
        delivery = Delivery.ToBlock(LentContent(buffers, core.dials.clock))
    }

    private fun giveUpLent() {
        val to = delivery
        if (to is Delivery.ToBlock) to.content.leave()
        if (last === HopEnd.Begun) leave()
    }

    @Suppress("UNCHECKED_CAST")
    private fun notLent(): HttpResult<Nothing> =
        when (val answer = resulted(false, emptyMap()) as HttpResult<Any>) {
            // An interceptor's own value has no response for the block to read.
            is HttpResult.Success -> HttpResult.NoResponse(End.Threw(IllegalStateException(NOTHING_TO_READ)))
            else -> answer as HttpResult<Nothing>
        }

    /** The head of the 2xx being lent, valid until the call is given back. */
    internal fun lentHead(): LentHead {
        val held =
            when (val kept = reception.keptHead()) {
                is HeadKept.Of -> kept.fields
                is HeadKept.Octets -> kept.octets.fields(keptMemory())
                HeadKept.None -> FieldList(keptMemory())
            }
        return LentHead(Status(reception.status), reception.version, held)
    }

    /** The redirects that led to the answer. */
    internal fun chain(): RedirectChain = journey.chain

    /** The block is over with [content]: a content that came whole leaves the connection reusable, any other ends its stream. */
    internal fun lentOver(content: LentContent) {
        content.leave()
        if (content.isOver) return recycle()
        if (lease.on is Conn && draft.content !is RequestContent.Written && content.isNearlyOver()) {
            readOn(content)
        } else {
            leave()
        }
        journey.close()
    }

    /**
     * The little that is left of the content comes in by itself and is dropped, and the HTTP/1.1 connection is then used again; nobody waits.
     * One whose server does not send it soon is closed. This exchange is the connection's until then, so it is not used again.
     */
    private fun readOn(content: LentContent) {
        abandon()
        val r = reception
        r.owns(journey.giveUpFields())
        r.owns(draft.giveUpFields(goesOn = false))
        r.owns(draft.giveUpContent(goesOn = false))
        val clock = core.dials.clock
        core.scope
            .launch {
                clock.sleepUntil(clock.now().after(LEFTOVER_WITHIN))
                if (!content.isOver) r.cut()
            }.invokeOnCompletion { r.discard() }
    }

    private fun recycle() {
        // An attempt the caller left may still be read by its lane, or a run still be under way: never pooled again.
        if (!life.isOver) {
            if (life.hasLeft && !life.isRunning) {
                reception.discard()
                journey.close()
            }
            return
        }
        lease.over()
        journey.close()
        tracking.over(NOTHING_MORE)
        tracking = CallProgress.Off
        reception.rest()
        draft.rest()
        decoder = Bodies.Discard
        answers.rest()
        ran = GAVE_UP
        delivery = Delivery.Decoded
        toCaller.each = NoHandler
        onConnection.each = NoPieceHandler
        core.exchanges.giveBack(this)
    }

    override fun toString(): String = "Exchange($draft, $reception)"

    private suspend inline fun <R> offMain(crossinline block: () -> R): R =
        if (onMain()) withContext(workOf(settings.dispatcher)) { block() } else block()

    @Suppress("NOTHING_TO_INLINE")
    private suspend inline fun onMain(): Boolean = isMain(currentCoroutineContext())

    private fun isMain(context: CoroutineContext): Boolean = context[ContinuationInterceptor] is MainCoroutineDispatcher

    private companion object {
        val NO_RESULT: CallResult<Any> = CallResult.ok(Unit)

        /** A run its interceptor left. */
        val GAVE_UP: CallResult<Any> = CallResult.failed(End.WeReset(EndCode.None))
        val STREAMING: CallResult<Any> = CallResult.ok(Unit)

        /** How long an HTTP/1.1 connection may take for the last few bytes of a content nobody reads. */
        val LEFTOVER_WITHIN = 1.seconds

        /** A call that ended with no connection's say in it. */
        val NOTHING_MORE: End = End.WeFinished
        val BUSY = Busy(HttpBusy.Connections)
    }
}

/** What a call whose 2xx a block reads came to. */
internal sealed interface Lent {
    class Open(
        val content: LentContent,
    ) : Lent

    /** Any other answer, or none. */
    class Answered(
        val result: HttpResult<Nothing>,
    ) : Lent
}

private const val NOTHING_TO_READ = "an interceptor answered a call whose response its caller's block reads"

/** An interceptor ran its call's attempt while a run of it was still under way. */
@ExperimentalHttpApi
public class AttemptRunning : IllegalStateException() {
    override fun toString(): String = "AttemptRunning"
}

/** The server's `Keep-Alive: timeout=N` in nanoseconds, or [Pool.NO_KEEP_ALIVE]. */
internal fun keepAliveTimeout(fields: Fields): Long {
    for (i in 0 until fields.size) {
        if (!fields.name(i).text.equals(FieldNames.KeepAlive.text, ignoreCase = true)) continue
        return fields.valueBytes(i) { b, from, to -> timeoutParam(b, from, to) }
    }
    return Pool.NO_KEEP_ALIVE
}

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
