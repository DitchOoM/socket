@file:OptIn(com.ditchoom.buffer.InternalBufferApi::class, com.ditchoom.sansio.InternalSansIoApi::class, InternalHttpApi::class)

package com.ditchoom.http.h1

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.byteSegmentsOf
import com.ditchoom.buffer.pool.handleOf
import com.ditchoom.http.ContentLength
import com.ditchoom.http.ContentLengthMismatch
import com.ditchoom.http.ContentOutlet
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.FieldNames
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.HttpWatch
import com.ditchoom.http.InternalHttpApi
import com.ditchoom.http.MessageContent
import com.ditchoom.http.Method
import com.ditchoom.http.RequestEvents
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.Status
import com.ditchoom.http.nameIs
import com.ditchoom.http.server.HttpServerOptions
import com.ditchoom.http.server.ServerLimits
import com.ditchoom.http.server.ServerWaits
import com.ditchoom.http.tell
import com.ditchoom.http.valueBytes
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Limit
import com.ditchoom.outcome.LossKind
import com.ditchoom.sansio.CloseAsker
import com.ditchoom.sansio.CloseWaits
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.Inlet
import com.ditchoom.sansio.Level
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Next
import com.ditchoom.sansio.Outlet
import com.ditchoom.sansio.Put
import com.ditchoom.sansio.Want
import com.ditchoom.sansio.asEnd

/**
 * The server role of one HTTP/1.1 connection, a sans-io [Machine]. Requests are read as they arrive and handed to
 * [requests]; responses go out in the order the requests came (RFC 9112 §9.3.2), whatever order they are given in. Its
 * commands run on the lane (from an operation's `run`); they only record what is owed, and [onFlush] writes it.
 *
 * - Each request head goes to [Requests.request], its content to the [RequestEvents] answered, as kept pieces (no
 *   copy; holding them is the backpressure). Up to [H1ServerSettings.maxInFlight] requests are read ahead of their
 *   responses; a request past that is not read, and the connection closes after the ones before it.
 * - [respond] answers one with a head and [MessageContent], framed by the head's Content-Length or chunked
 *   (`transfer-encoding: chunked` is added when the head declares neither; to an HTTP/1.0 client the connection's close
 *   ends it). HEAD, 204 and 304 responses carry no content (RFC 9112 §6.3).
 * - A request with `Expect: 100-continue` gets `100 Continue` once it is the one being answered and has no response
 *   yet; a final response before its content closes the connection after it (RFC 9110 §10.1.1).
 * - [switchTo] answers a request that may switch protocols (an Upgrade field, or CONNECT) with 101 (or 2xx): every later
 *   byte and call goes to the machine it was given. No request after one that may switch is read until it is answered.
 * - Bytes that cannot be a request (every smuggling vector the request parser refuses, a head over its bounds) are
 *   answered with [answerFor]'s status (414 for a request line over the head bound) and `connection: close`, after
 *   every earlier response; nothing after them is read. A peer that finishes inside a request is
 *   `End.Truncated`, which aborts the connection.
 *
 * Steady state allocates nothing: a request read in place, a response head written from a
 * [com.ditchoom.http.FieldList], the exchanges kept in a ring made once.
 */
@ExperimentalHttpApi
public class H1Server(
    settings: H1ServerSettings,
    /**
     * How long it waits for the client, and how large a head may be. A machine sees no byte leave and holds no body, so [ServerWaits.write] and
     * [ServerLimits.unreadBody] are for whoever runs it: the servers of `:http` keep them. A
     * wait that passes is an `End.Lost` whose [H1Loss] names what was late; [ServerWaits.idle] ends the connection in order, and is also how long
     * the client's end is awaited after ours.
     */
    options: HttpServerOptions,
    /** Where a response head or trailer section larger than the room a link's output lends is built, and linked whole. */
    private val memory: BufferFactory,
    private val requests: Requests,
) : Machine {
    private val ring = settings.maxInFlight
    private val headNanos = nanosOf(options.waits.head.toDuration())
    private val idleNanos = nanosOf(options.waits.idle.toDuration())
    private val contentNanos = nanosOf(options.waits.content.toDuration())
    private val parser = RequestParser(options.limits.head)
    private val chunks = ChunkedDecoder(options.limits.head)

    // A call layer that runs an app's handlers tells more, and is told more ([H1Handlers]).
    private val watch: HttpWatch = if (requests is H1Handlers) requests.watch else HttpWatch.Off
    private val serving = if (requests is H1Handlers) YES else NO

    // ── the exchanges read and not yet over, by sequence modulo the ring ─────────────────────────────────────────
    private val slotEvents = Array<RequestEvents>(ring) { NoRequestEvents }

    // The method's token, not the Method: an array of a value class boxes every store.
    private val slotMethod = Array(ring) { Method.Get.token }
    private val slotFlags = IntArray(ring)
    private val slotHead = Array(ring) { NoResponse }
    private val slotContent = Array(ring) { MessageContent.None }
    private val slotThen = Array<Machine>(ring) { NoMachine }
    private val slotFraming = IntArray(ring)
    private val slotDeclared = LongArray(ring)

    /** The oldest exchange whose response is not written whole: the one being answered. */
    private var first = 0L

    /** The sequence the next request read takes. */
    private var next = 0L

    // ── the request being read ───────────────────────────────────────────────────────────────────────────────────
    private var readPhase = R_HEAD
    private var readSeq = 0L
    private var reading = NO
    private var readEvents: RequestEvents = NoRequestEvents
    private var bodyLeft = 0L
    private var messageBytes = 0L
    private var expectedTotal = 0L
    private var stopAfterContent = NO
    private var awaitFinished = NO

    // YES when bytes were left unread while a switch was undecided: the flush that decides it answers Next.Reoffer.
    private var heldUnread = NO
    private var inRequestCall = NO

    // How many more bytes of content its handler left are read, and until when: NEVER while no handler left any, FROM_NOW until the next flush reads the clock.
    private var leftBytes = NEVER
    private var leftDeadline = NEVER

    // ── the response being written: exchange [first] ─────────────────────────────────────────────────────────────
    private var writePhase = W_WAIT
    private var outFraming = OUT_NONE
    private var declared = 0L
    private var offered = 0L
    private var chunkEndOwed = 0

    // The handle of the piece a full link left with us after its chunk size line went out: owned, closed when it is gone.
    private var pending = 0L
    private var hasPending = NO
    private var closesAfter = NO
    private var rejectOwed = NO
    private var rejectStatus = Status.BadRequest

    // The interim head owed to the exchange [interimSeq]; NO_EXCHANGE when none is.
    private var interimHead = NoResponse
    private var interimSeq = NO_EXCHANGE

    // ── deadlines, as readings of the session's clock; NEVER when not running ────────────────────────────────────
    private var nowRaw = 0L
    private var headDeadline = NEVER
    private var contentDeadline = NEVER
    private var idleDeadline = NEVER

    /** Since when this side has not been reading ([Outlet.readsStarved]), or [NEVER]: the deadlines above are for the peer's slowness and stand still meanwhile. */
    private var pausedAt = NEVER

    // ── the connection ───────────────────────────────────────────────────────────────────────────────────────────
    private var conn = C_OPEN
    private var failure: End = End.WeFinished
    private var failedHow = F_NONE
    private var out: Outlet = NoOutlet
    private var above: Machine = NoMachine

    private val contentOutlet =
        object : ContentOutlet {
            override fun piece(piece: ByteSegments): Put = offerPiece(piece)

            override fun finish(trailers: Fields): Put = offerFinish(trailers)
        }

    /**
     * Answers [exchange] with [head] and [content] ([MessageContent.None] for none). [Answered.Closed] once the
     * connection writes no more responses.
     *
     * @throws AlreadyAnswered when [exchange] has a response.
     * @throws UnknownExchange when this connection never read [exchange].
     * @throws NotAFinalStatus when [head]'s status is 1xx but 101.
     * @throws UpgradeMismatch when [head] would switch protocols (101, or 2xx to CONNECT): use [switchTo].
     * @throws ContentFramingMismatch when [head]'s framing fields and [content] disagree, or when [head] is chunked for
     *   an HTTP/1.0 client or frames a 204.
     * @throws FramingConflict when [head] holds both Content-Length and Transfer-Encoding.
     * @throws NotHttp1 when [head]'s version is not 1.x.
     * @throws com.ditchoom.http.InvalidSyntax when a field name or value breaks RFC 9110 §5.
     */
    public fun respond(
        exchange: H1Exchange,
        head: ResponseHead,
        content: MessageContent,
    ): Answered = respond(exchange, head, content, H1Serving.LENGTH_UNKNOWN)

    /**
     * As the other [respond], for content known to be [length] bytes (or [H1Serving.LENGTH_UNKNOWN]): a head that declares neither a length nor a coding
     * goes out with this Content-Length and not chunked.
     */
    @InternalHttpApi
    public fun respond(
        exchange: H1Exchange,
        head: ResponseHead,
        content: MessageContent,
        length: Long,
    ): Answered {
        val known = length
        val slot = answerable(exchange)
        if (slot < 0) return Answered.Closed
        H1Writer.checkResponse(head)
        val code = head.status.code
        val method = slotMethod[slot]
        if (code == 101 || (method == Method.Connect.token && code in 200..299)) throw UpgradeMismatch()
        if (code < 200) throw NotAFinalStatus(head.status)
        val flags = slotFlags[slot]
        val fields = head.fields
        var lengths = 0
        var length = -1L
        var codings = 0
        var chunkedOnly = 0
        var asks = ConnectionAsk.Nothing
        var connection = 0
        for (i in 0 until fields.size) {
            when {
                fields.nameIs(i, FieldNames.ContentLength) -> {
                    lengths++
                    val one = fields.valueBytes(i) { b, from, to -> ContentLength.read(b, from, to).fold({ it }, { -1L }) }
                    if (one < 0 || (length >= 0 && one != length)) throw ContentFramingMismatch()
                    length = one
                }
                fields.nameIs(i, FieldNames.TransferEncoding) -> {
                    codings++
                    if (fields.valueBytes(i) { b, from, to -> tokenIs(b, from, to, CHUNKED) }) chunkedOnly++
                }
                fields.nameIs(i, FieldNames.Connection) -> {
                    connection = F_RESP_CONNECTION
                    asks = asks and connectionAsk(fields, i)
                }
            }
        }
        val http10 = flags and F_HTTP10 != 0
        val framing =
            when {
                code == 204 && (lengths > 0 || codings > 0) -> throw ContentFramingMismatch()
                // A response to HEAD has no content on the wire whatever the handler offers: it runs as it would for GET and its content is
                // dropped, the head as it would be for GET (RFC 9110 section 9.3.2); a 204 or a 304 with content is the handler's mistake.
                method == Method.Head.token -> OUT_NONE
                code == 204 || code == 304 -> {
                    if (content !== MessageContent.None) throw ContentFramingMismatch()
                    OUT_NONE
                }
                codings > 0 -> {
                    if (codings != 1 || chunkedOnly != 1 || http10) throw ContentFramingMismatch()
                    OUT_CHUNKED
                }
                lengths > 0 -> {
                    if (content === MessageContent.None && length > 0) throw ContentFramingMismatch()
                    OUT_LENGTH
                }
                content === MessageContent.None -> OUT_LENGTH_ADDED
                known >= 0 -> OUT_LENGTH_KNOWN
                http10 -> OUT_UNTIL_CLOSE
                else -> OUT_CHUNKED_ADDED
            }
        slotHead[slot] = head
        slotContent[slot] = if (framing == OUT_NONE) MessageContent.None else content
        slotFraming[slot] = framing
        slotDeclared[slot] =
            if (framing == OUT_LENGTH) {
                length
            } else if (framing == OUT_LENGTH_KNOWN) {
                known
            } else {
                0
            }
        slotFlags[slot] = flags or F_ANSWERED or connection or (if (asks == ConnectionAsk.Close) F_RESP_CLOSES else 0)
        if (flags and (F_EXPECT or F_CONTINUE_SENT or F_REQ_DONE) == F_EXPECT) {
            // Answered before 100 Continue: the client may never send the content, so none of it is read, whenever its
            // bytes came, and the connection closes after the answer (RFC 9110 §10.1.1).
            slotFlags[slot] = slotFlags[slot] or F_DROP_CONTENT
            if (inRequestCall == NO && reading == YES && readSeq == exchange.sequence) dropContent()
        } else if (asks == ConnectionAsk.Close || framing == OUT_UNTIL_CLOSE) {
            // The connection ends after this answer: no request after it is read from now on, whenever its bytes came.
            if (reading == YES) {
                stopAfterContent = YES
            } else if (readPhase == R_HEAD || readPhase == R_AWAIT) {
                readPhase = R_DONE
            }
        }
        return Answered.Taken
    }

    /**
     * Answers [exchange], a request that may switch protocols, with [head]: 101 to an Upgrade field, 2xx to CONNECT.
     * Once [head] is written (after the request's content) the exchange ends with `End.WeFinished` and [then] gets
     * every later byte and call, opening in the same flush. [Answered.Closed] once the connection writes no more
     * responses.
     *
     * @throws AlreadyAnswered when [exchange] has a response.
     * @throws UnknownExchange when this connection never read [exchange].
     * @throws UpgradeMismatch when the request cannot switch, or [head]'s status is not the one that switches it.
     * @throws ContentFramingMismatch when a 2xx to CONNECT has Content-Length or Transfer-Encoding (RFC 9110 §9.3.6).
     * @throws FramingConflict when [head] holds both Content-Length and Transfer-Encoding.
     * @throws NotHttp1 when [head]'s version is not 1.x.
     * @throws com.ditchoom.http.InvalidSyntax when a field name or value breaks RFC 9110 §5.
     */
    public fun switchTo(
        exchange: H1Exchange,
        head: ResponseHead,
        then: Machine,
    ): Answered {
        val slot = answerable(exchange)
        if (slot < 0) return Answered.Closed
        val flags = slotFlags[slot]
        if (flags and F_MAY_SWITCH == 0) throw UpgradeMismatch()
        H1Writer.checkResponse(head)
        val code = head.status.code
        if (slotMethod[slot] == Method.Connect.token) {
            if (code !in 200..299) throw UpgradeMismatch()
            val fields = head.fields
            for (i in 0 until fields.size) {
                if (fields.nameIs(i, FieldNames.ContentLength) || fields.nameIs(i, FieldNames.TransferEncoding)) {
                    throw ContentFramingMismatch()
                }
            }
        } else if (code != 101) {
            throw UpgradeMismatch()
        }
        slotHead[slot] = head
        slotThen[slot] = then
        slotFraming[slot] = OUT_SWITCH
        slotFlags[slot] = flags or F_ANSWERED
        return Answered.Taken
    }

    /**
     * Closes the connection in order: no request after the ones read (and the one whose content is being read) is read,
     * and the connection finishes once they are answered. Now when idle.
     */
    public fun close() {
        if (conn != C_OPEN) return
        watch.tell(Http1, Level.Info) { link ->
            H1CloseAsked(link, CloseAsker.App, if (first == next) CloseWaits.Nothing else CloseWaits.ExchangeInFlight)
        }
        if (reading == YES) stopAfterContent = YES else readPhase = R_DONE
    }

    /**
     * How the connection ended, given [link], the end its link reported: a failure this side recorded (a request it
     * refused, a truncation) when there was one, else [link] itself. What a session's `verdict` answers.
     */
    public fun verdict(link: Failure): Failure = if (failedHow != F_NONE) failure else link

    // ── what a call layer that runs handlers tells ([H1Handlers]) ────────────────────────────────────────────────

    /**
     * An informational head (100 to 199 but 101) before the response of [exchange]; it is written once every earlier response is. An HTTP/1.0
     * client is sent none (RFC 9110 section 15.2), and its handler need not know.
     *
     * @throws ContentFramingMismatch when [head] declares content (RFC 9110 section 8.6).
     */
    @InternalHttpApi
    public fun interim(
        exchange: H1Exchange,
        head: ResponseHead,
    ): H1InterimAnswer {
        val code = head.status.code
        if (code !in 100..199 || code == 101) return H1InterimAnswer.WrongStatus
        if (conn != C_OPEN) return H1InterimAnswer.Closed
        if (exchange.sequence !in first until next) return H1InterimAnswer.Gone
        val flags = slotFlags[slotOf(exchange.sequence)]
        if (flags and F_ANSWERED != 0) return H1InterimAnswer.Gone
        if (interimSeq != NO_EXCHANGE) return H1InterimAnswer.Busy
        H1Writer.checkResponse(head)
        for (i in 0 until head.fields.size) {
            if (head.fields.nameIs(i, FieldNames.ContentLength) || head.fields.nameIs(i, FieldNames.TransferEncoding)) {
                throw ContentFramingMismatch()
            }
        }
        if (flags and F_HTTP10 != 0) return H1InterimAnswer.Taken
        interimHead = head
        interimSeq = exchange.sequence
        return H1InterimAnswer.Taken
    }

    /** Whether requests that were read are still to be answered: not once the connection ended, or closes after a response that said so. */
    @InternalHttpApi
    public val standing: H1Standing get() = if (conn == C_OPEN && closesAfter == NO) H1Standing.Answering else H1Standing.Over

    /** The handler of [exchange] reads the request's content: `100 Continue` goes out when the request expects it (RFC 9110 section 10.1.1). */
    @InternalHttpApi
    public fun contentWanted(exchange: H1Exchange) {
        if (exchange.sequence !in first until next) return
        val slot = slotOf(exchange.sequence)
        slotFlags[slot] = slotFlags[slot] or F_CONTINUE_WANTED
    }

    /**
     * The handler of [exchange] has returned. What it left of the request's content is read and dropped, so that the connection can carry the next
     * request: up to [H1Serving.LEFT_BYTES] and for [H1Serving.LEFT_FOR]; content that is or gets longer is not read, and the connection ends after the response.
     */
    @InternalHttpApi
    public fun handlerReturned(exchange: H1Exchange) {
        if (conn != C_OPEN || reading == NO || readSeq != exchange.sequence) return
        leaveRest()
    }

    /**
     * Nothing tells this machine when the app is done with a request's content, but its response being written whole: an app may answer while
     * it still reads (an echo, a proxy), and that is not over until the response is. From then on what is left of the content is read up to the
     * same bounds as when a handler returned ([H1Handlers] says that, with [handlerReturned]). A request that switches protocols has its content
     * read before the answer is written, so it has none left.
     */
    private fun answeredLeavesRest(seq: Long) {
        if (serving == YES || reading == NO || readSeq != seq) return
        if (slotFlags[slotOf(seq)] and (F_ANSWERED or F_DROP_CONTENT) != F_ANSWERED) return
        leaveRest()
    }

    /** What is left of the request being read is read up to [H1Serving.LEFT_BYTES] and for [H1Serving.LEFT_FOR]; content that is or gets longer is dropped. */
    private fun leaveRest() {
        if (readPhase == R_LENGTH && bodyLeft > H1Serving.LEFT_BYTES) return leaveContent()
        leftBytes = H1Serving.LEFT_BYTES
        leftDeadline = FROM_NOW
    }

    /** The handler of [exchange] threw [cause]: 500 when nothing of its response went out, else the connection is cut. The observer hears the throw. */
    @InternalHttpApi
    public fun handlerThrew(
        exchange: H1Exchange,
        cause: Throwable,
    ): Unit = giveUp(exchange, End.Threw(cause))

    /** The handler of [exchange] gave up its response (it was cancelled, or what it wrote cannot be taken back): as [handlerThrew]. */
    @InternalHttpApi
    public fun handlerLeft(exchange: H1Exchange): Unit = giveUp(exchange, End.WeReset(EndCode.None))

    private fun giveUp(
        exchange: H1Exchange,
        end: End,
    ) {
        val seq = exchange.sequence
        if (conn != C_OPEN || seq !in first until next) return
        val slot = slotOf(seq)
        val flags = slotFlags[slot]
        if (flags and F_SERVER_ERROR != 0) return
        val begun = seq == first && writePhase != W_WAIT
        watch.tell(Http1, Level.Warning) { link ->
            val then = if (begun) H1Then.Closing(H1CloseReason.Failed) else H1Then.Reusable
            H1ExchangeEnded(link, H1Outcome.Cut(end), (if (readSeq == seq) messageBytes else 0L).bytes, then)
        }
        if (begun) {
            fail(end)
            return
        }
        // Whatever head it had given is not sent.
        slotFlags[slot] = flags and (F_ANSWERED or F_RESP_CLOSES or F_RESP_CONNECTION).inv()
        slotThen[slot] = NoMachine
        if (interimSeq == seq) interimSeq = NO_EXCHANGE
        respond(exchange, ServerError, MessageContent.None).let { }
    }

    /** The client took not one byte of what waits for it for as long as it may: the connection is cut. */
    @InternalHttpApi
    public fun sendStalled(): Next {
        if (conn != C_FAILED) {
            val stalled = End.Lost(LossKind.CallSilent)
            tellRefused(stalled)
            fail(stalled)
        }
        return Next.abort(ABORT)
    }

    private fun tellRefused(why: End.Broke) = watch.tell(Http1, Level.Problem) { link -> H1Refused(link, why) }

    override fun onBytes(
        input: Inlet,
        mark: Mark,
        now: Nanos,
    ): Want {
        // The peer's finish was read while the switch was undecided, ahead of bytes left unread: it follows them now.
        val undecided = conn == C_OPEN && readPhase == R_AWAIT
        val at = if (awaitFinished == YES && mark == Mark.None && !undecided) Mark.Finished else mark
        if (at != mark) awaitFinished = NO
        if (conn == C_SWITCHED) return above.onBytes(input, at, now)
        if (conn == C_FAILED) return Want.stop(ABORT)
        nowRaw = now.raw
        val b = input.bytes
        if (b.hasRemaining()) idleDeadline = NEVER
        while (true) {
            when (readPhase) {
                R_HEAD -> {
                    if (!b.hasRemaining()) break
                    if (next - first >= ring) {
                        // Past the pipelining bound: the connection closes after the requests read, which the client
                        // sends again elsewhere (RFC 9112 §9.3.2). Reading on would let one client queue without bound.
                        readPhase = R_DONE
                        return Want.stop(ABORT)
                    }
                    val step = parser.parse(b, { STEP_MORE }, { head -> onRequest(head) }, { failed -> reject(failed) })
                    if (step == STEP_MORE) {
                        if (headDeadline == NEVER) headDeadline = after(headNanos)
                        break
                    }
                    if (step == STEP_STOP) return Want.stop(ABORT)
                }
                R_LENGTH -> {
                    val n = if (bodyLeft < b.remaining()) bodyLeft.toInt() else b.remaining()
                    if (n == 0) break
                    readEvents.piece(input.keepForReader(n))
                    contentDeadline = after(contentNanos)
                    messageBytes += n
                    bodyLeft -= n
                    if (bodyLeft == 0L) contentDone(Fields.Empty) else countLeft(n)
                }
                R_CHUNKED -> {
                    val at = b.position()
                    val step =
                        chunks.decode(b, { length ->
                            readEvents.piece(input.keepForReader(length))
                            STEP_ON
                        }, { STEP_MORE }, { _ -> STEP_DONE }, { failed -> reject(failed) })
                    if (b.position() != at) contentDeadline = after(contentNanos)
                    messageBytes += b.position() - at
                    if (step == STEP_MORE || step == STEP_ON) countLeft(b.position() - at)
                    if (step == STEP_MORE) break
                    if (step == STEP_STOP) return Want.stop(ABORT)
                    if (step == STEP_DONE) contentDone(chunks.trailers.fields)
                }
                R_AWAIT -> break
                else -> return Want.stop(ABORT)
            }
        }
        heldUnread = if (readPhase == R_AWAIT && b.hasRemaining()) YES else NO
        if (heldUnread == YES && b.remaining() > H1Serving.AHEAD_BYTES) {
            return abort(End.Overrun(Limit.MessageBytes, H1Serving.AHEAD_BYTES.toLong()))
        }
        if (at == Mark.Finished) return peerFinished(b)
        return Want.More
    }

    override fun onFlush(
        out: Outlet,
        now: Nanos,
    ): Next {
        if (conn == C_SWITCHED) return above.onFlush(out, now)
        nowRaw = now.raw
        if (leftDeadline == FROM_NOW) leftDeadline = after(H1Serving.LEFT_FOR.inWholeNanoseconds)
        if (conn == C_FAILED) return Next.abort(ABORT)
        // A wait that ran out before this side stopped reading is the peer's: it ends now, as it would have.
        if (conn == C_OPEN && pausedAt == NEVER) expire()
        holdWaitsWhileStarved(out)
        if (conn != C_OPEN) return lingering(now)
        val owed = writeOwed(out, now)
        if (conn == C_CLOSED) return lingering(now)
        if (conn != C_OPEN || owed != Next.Idle) return owed
        if (heldUnread == YES && readPhase != R_AWAIT) {
            // A declined switch: what was pipelined behind it is read now, not when another byte arrives.
            heldUnread = NO
            if (readPhase == R_HEAD) return Next.Reoffer
        }
        return wake()
    }

    /** After our end the client's is awaited [ServerWaits.idle] at most; past it the link is reset. */
    private fun lingering(now: Nanos): Next =
        when {
            pausedAt != NEVER -> Next.Idle
            now.raw >= idleDeadline && !outputWaits() -> Next.abort(ABORT)
            now.raw >= idleDeadline -> {
                idleDeadline = after(idleNanos)
                Next.wakeAt(Nanos(idleDeadline))
            }
            else -> Next.wakeAt(Nanos(idleDeadline))
        }

    /**
     * The waits of this machine are for the peer: while every receive chunk is held ([Outlet.readsStarved]) nothing the peer sends can arrive, which is
     * this side's doing. They stand still then, and when reads go on each has what it had left. The lane runs a flush when reads stop and one when they go on.
     */
    private fun holdWaitsWhileStarved(out: Outlet) {
        if (out.readsStarved) {
            if (pausedAt == NEVER) pausedAt = nowRaw
        } else if (pausedAt != NEVER) {
            val held = nowRaw - pausedAt
            headDeadline = later(headDeadline, held)
            contentDeadline = later(contentDeadline, held)
            leftDeadline = later(leftDeadline, held)
            idleDeadline = later(idleDeadline, held)
            pausedAt = NEVER
        }
    }

    private fun later(
        deadline: Long,
        by: Long,
    ): Long = if (deadline == NEVER || by > NEVER - deadline) NEVER else deadline + by

    /** Writes what is owed, in the exchanges' order. */
    private fun writeOwed(
        out: Outlet,
        now: Nanos,
    ): Next {
        while (true) {
            if (first == next) {
                if (readPhase != R_DONE) return Next.Idle
                if (rejectOwed == YES) {
                    if (H1Writer.writeRejection(rejectStatus, out.buffer()) == Put.Full) return Next.Idle
                    rejectOwed = NO
                }
                finishConnection(out)
                return Next.Idle
            }
            val slot = slotOf(first)
            val flags = slotFlags[slot]
            if (writePhase == W_WAIT) {
                if (interimSeq == first) {
                    if (writeHead(interimHead, 0, 0, out) == Put.Full) return Next.Idle
                    interimSeq = NO_EXCHANGE
                    interimHead = NoResponse
                }
                if (flags and F_ANSWERED == 0) {
                    val expects = flags and (F_EXPECT or F_CONTINUE_SENT) == F_EXPECT
                    if (expects && (serving == NO || flags and F_CONTINUE_WANTED != 0) && reading == YES && readSeq == first) {
                        if (H1Writer.writeContinue(out.buffer()) == Put.Full) return Next.Idle
                        slotFlags[slot] = flags or F_CONTINUE_SENT
                        // The client was asked for it now, and not when its head came.
                        if (serving == YES) contentDeadline = after(contentNanos)
                    }
                    return Next.Idle
                }
                if (flags and F_SERVER_ERROR != 0) {
                    if (H1Writer.writeRejection(rejectStatus, out.buffer()) == Put.Full) return Next.Idle
                    closesAfter = YES
                    if (responseDone(slot, out) == STOPPED) return Next.Idle
                    continue
                }
                val framing = slotFraming[slot]
                if (framing == OUT_SWITCH) {
                    // The new protocol starts after the whole request (RFC 9110 §7.8): its content is read first.
                    if (flags and F_REQ_DONE == 0) return Next.Idle
                    if (writeHead(slotHead[slot], 0, 0, out) == Put.Full) return Next.Idle
                    return switchNow(slot, out, now)
                }
                val closes =
                    flags and (F_REQ_CLOSE or F_RESP_CLOSES) != 0 ||
                        framing == OUT_UNTIL_CLOSE ||
                        flags and F_DROP_CONTENT != 0 ||
                        // The last request that is read: said also while its own content still arrives.
                        ((readPhase == R_DONE || stopAfterContent == YES) && first == next - 1 && rejectOwed == NO)
                var added =
                    when (framing) {
                        OUT_LENGTH_ADDED -> H1Writer.ADD_LENGTH_ZERO
                        OUT_CHUNKED_ADDED -> H1Writer.ADD_CHUNKED
                        OUT_LENGTH_KNOWN -> H1Writer.ADD_LENGTH
                        else -> 0
                    }
                if (closes) {
                    if (flags and F_RESP_CLOSES == 0) added = added or H1Writer.ADD_CLOSE
                } else if (flags and (F_KEEP_ALIVE_10 or F_RESP_CONNECTION) == F_KEEP_ALIVE_10) {
                    added = added or H1Writer.ADD_KEEP_ALIVE
                }
                if (writeHead(slotHead[slot], added, slotDeclared[slot], out) == Put.Full) return Next.Idle
                closesAfter = if (closes) YES else NO
                outFraming =
                    when (framing) {
                        OUT_LENGTH_ADDED, OUT_LENGTH_KNOWN -> OUT_LENGTH
                        OUT_CHUNKED_ADDED -> OUT_CHUNKED
                        else -> framing
                    }
                declared = slotDeclared[slot]
                offered = 0
                chunkEndOwed = 0
                writePhase = W_CONTENT
            }
            if (writePhase == W_CONTENT) {
                val content = slotContent[slot]
                if (content === MessageContent.None) {
                    if (outFraming == OUT_CHUNKED && H1Writer.writeLastChunk(Fields.Empty, out.buffer()) == Put.Full) return Next.Idle
                    writePhase = W_DONE
                } else {
                    this.out = out
                    if (hasPending == NO || out.link(byteSegmentsOf(pending), Mark.None) == Put.Taken) {
                        hasPending = NO
                        pending = 0L
                        content.writeTo(contentOutlet)
                    }
                    this.out = NoOutlet
                    if (writePhase != W_DONE) return Next.Idle
                }
            }
            if (responseDone(slot, out) == STOPPED) return Next.Idle
        }
    }

    /** Whether the client still takes what was written: such a connection is not idle. */
    private fun outputWaits(): Boolean = requests is H1Handlers && requests.outputWaits()

    /** Writes [head] whole: in the outlet's room, or, one that needs more than that room ever is, in memory of its own that is linked. */
    private fun writeHead(
        head: ResponseHead,
        added: Int,
        length: Long,
        out: Outlet,
    ): Put {
        if (H1Writer.writeResponse(head, added, length, out.buffer()) == Put.Taken) return Put.Taken
        return H1Writer.linkLarge(H1Writer.size(head) + H1Writer.responseAddedSize(added, length), memory, out) {
            H1Writer.writeResponse(head, added, length, it).discard()
        }
    }

    override fun onEnd(
        end: Failure,
        now: Nanos,
    ) {
        dropPending()
        if (conn == C_SWITCHED) {
            conn = C_ENDED
            above.onEnd(end, now)
            return
        }
        conn = C_ENDED
        val verdict = verdict(end).asEnd()
        if (reading == YES) {
            reading = NO
            val slot = slotOf(readSeq)
            slotFlags[slot] = slotFlags[slot] or F_REQ_DONE
            val events = readEvents
            readEvents = NoRequestEvents
            events.contentEnded(verdict, Fields.Empty)
            if (readSeq < first) retire(slot, verdict)
        }
        while (first < next) retire(slotOf(first++), verdict)
    }

    override fun toString(): String = "H1Server(conn=$conn, read=$readPhase, write=$writePhase, exchanges=$first..$next)"

    // ── inbound ──────────────────────────────────────────────────────────────────────────────────────────────────

    private fun onRequest(head: ReceivedRequest): Int {
        val seq = next
        val slot = slotOf(seq)
        val fields = parser.scanner.fields
        val http10 = head.version.minor == 0
        var flags = if (http10) F_HTTP10 else 0
        if (head.persistence == Persistence.Close) {
            flags = flags or F_REQ_CLOSE
        } else if (http10) {
            flags = flags or F_KEEP_ALIVE_10
        }
        var upgrades = 0
        for (i in 0 until fields.count) {
            when (fields.id(i)) {
                // RFC 9110 §10.1.1: an HTTP/1.0 request's 100-continue is ignored.
                Ids.EXPECT ->
                    if (!http10 && tokenIs(fields.buffer, fields.valueStart(i), fields.valueEnd(i), CONTINUE)) flags = flags or F_EXPECT
                Ids.UPGRADE -> upgrades++
            }
        }
        val method = head.method
        // RFC 9110 §7.8: an Upgrade field in an HTTP/1.0 request is ignored.
        if (method == Method.Connect || (upgrades > 0 && !http10)) flags = flags or F_MAY_SWITCH
        slotMethod[slot] = method.token
        slotFlags[slot] = flags
        slotEvents[slot] = NoRequestEvents
        next = seq + 1
        readSeq = seq
        reading = YES
        messageBytes = head.headBytes.toLong()
        headDeadline = NEVER
        inRequestCall = YES
        val events = requests.request(head, H1Exchange(seq))
        inRequestCall = NO
        slotEvents[slot] = events
        readEvents = events
        if (slotFlags[slot] and F_DROP_CONTENT != 0) {
            dropContent()
            return STEP_ON
        }
        head.framing.fold(
            none = { contentDone(Fields.Empty) },
            length = { count ->
                val bytes = count.inWholeBytes
                if (bytes == 0L) {
                    contentDone(Fields.Empty)
                } else {
                    bodyLeft = bytes
                    expectedTotal = messageBytes + bytes
                    contentDeadline = contentFrom(slot)
                    readPhase = R_LENGTH
                }
            },
            chunked = {
                contentDeadline = contentFrom(slot)
                readPhase = R_CHUNKED
            },
            // Neither is a request's framing (the parser decides only the three above): read as no content.
            untilClose = { contentDone(Fields.Empty) },
            switched = { contentDone(Fields.Empty) },
        )
        return STEP_ON
    }

    /** The wait for content begins with its head; where a client waits to be asked for it ([contentWanted]), once it is asked, or sends some unasked. */
    private fun contentFrom(slot: Int): Long = if (serving == YES && slotFlags[slot] and F_EXPECT != 0) NEVER else after(contentNanos)

    /** [bytes] of content were read: over what is read of content its handler left, no more is. */
    private fun countLeft(bytes: Int) {
        if (leftBytes == NEVER) return
        leftBytes -= bytes
        if (leftBytes <= 0) leaveContent()
    }

    /** The content its handler left is not read on, nor anything after it: the connection ends after the response. */
    private fun leaveContent() {
        val slot = slotOf(readSeq)
        slotFlags[slot] = slotFlags[slot] or F_DROP_CONTENT
        dropContent()
        if (slotFlags[slot] and F_RESP_DONE != 0) retire(slot, End.WeFinished)
    }

    /** The request being read was answered before 100 Continue, or its handler left too much: its content is not read, and nothing after it. */
    private fun dropContent() {
        reading = NO
        contentDeadline = NEVER
        leftBytes = NEVER
        leftDeadline = NEVER
        val slot = slotOf(readSeq)
        slotFlags[slot] = slotFlags[slot] or F_REQ_DONE
        readPhase = R_DONE
        val events = readEvents
        readEvents = NoRequestEvents
        events.contentEnded(End.WeFinished, Fields.Empty)
    }

    /** The request being read has all its content: its [trailers] go to it, and the next request is read unless it may not be. */
    private fun contentDone(trailers: Fields) {
        reading = NO
        contentDeadline = NEVER
        leftBytes = NEVER
        leftDeadline = NEVER
        val slot = slotOf(readSeq)
        val flags = slotFlags[slot] or F_REQ_DONE
        slotFlags[slot] = flags
        val events = readEvents
        readEvents = NoRequestEvents
        readPhase =
            when {
                flags and F_REQ_CLOSE != 0 || stopAfterContent == YES -> R_DONE
                flags and F_MAY_SWITCH != 0 && flags and F_RESP_DONE == 0 -> R_AWAIT
                else -> R_HEAD
            }
        events.contentEnded(End.PeerFinished, trailers)
        if (flags and F_RESP_DONE != 0) retire(slot, End.WeFinished)
    }

    /**
     * Bytes that are not a request: [failed] is the verdict; it is answered with its status after every earlier response
     * and the connection closes. Inside a request's content, that request gets the status unless it was answered.
     */
    private fun reject(failed: End.Broke): Int {
        tellRefused(failed)
        failure = failed
        failedHow = F_REJECTED
        rejectStatus = answerFor(failed)
        headDeadline = NEVER
        contentDeadline = NEVER
        leftBytes = NEVER
        leftDeadline = NEVER
        if (reading == YES) {
            reading = NO
            val slot = slotOf(readSeq)
            var flags = slotFlags[slot] or F_REQ_DONE or F_REQ_FAILED
            if (readSeq >= first && flags and F_ANSWERED == 0) flags = flags or F_ANSWERED or F_SERVER_ERROR
            slotFlags[slot] = flags
            val events = readEvents
            readEvents = NoRequestEvents
            readPhase = R_DONE
            events.contentEnded(failed, Fields.Empty)
            if (flags and F_RESP_DONE != 0) retire(slot, failed)
        } else {
            readPhase = R_DONE
            rejectOwed = YES
        }
        return STEP_STOP
    }

    private fun peerFinished(b: ReadBuffer): Want {
        when (readPhase) {
            R_HEAD -> {
                // Empty lines before a request line are not a request (RFC 9112 §2.2); anything else is one cut short.
                val unread = b.remaining()
                var blank = true
                for (i in b.position() until b.limit()) {
                    val c = b[i].toInt()
                    if (c != CR && c != LF) {
                        blank = false
                        break
                    }
                }
                if (!blank) return abort(End.Truncated(H1Frame.Head, unread + 1L, unread.toLong()))
                readPhase = R_DONE
            }
            R_LENGTH -> return abort(End.Truncated(H1Frame.Content, expectedTotal, messageBytes))
            R_CHUNKED -> {
                val received = messageBytes + b.remaining()
                return abort(End.Truncated(H1Frame.Chunked, received + 1, received))
            }
            R_AWAIT -> awaitFinished = YES
        }
        return Want.More
    }

    private fun abort(failed: End.Broke): Want {
        tellRefused(failed)
        return fail(failed)
    }

    private fun fail(failed: End): Want {
        failure = failed
        failedHow = F_ABORTED
        conn = C_FAILED
        dropPending()
        if (reading == YES) {
            reading = NO
            val slot = slotOf(readSeq)
            slotFlags[slot] = slotFlags[slot] or F_REQ_DONE or F_REQ_FAILED
            val events = readEvents
            readEvents = NoRequestEvents
            events.contentEnded(failed, Fields.Empty)
            if (readSeq < first) retire(slot, failed)
        }
        return Want.stop(ABORT)
    }

    /** Ends what is late: a head (408), content (408 when unanswered), or an idle connection (finished in order). */
    private fun expire() {
        if (headDeadline <= nowRaw && readPhase == R_HEAD) {
            reject(End.Lost(H1Loss.Head)).discardStep()
        } else if (leftDeadline <= nowRaw && reading == YES) {
            leaveContent()
        } else if (contentDeadline <= nowRaw && reading == YES) {
            reject(End.Lost(if (readPhase == R_CHUNKED) H1Loss.Chunked else H1Loss.Content)).discardStep()
        }
        if (idleDeadline <= nowRaw) {
            // One that is still taking its last response is not idle: it has another wait. ([wake] sets it.)
            idleDeadline = NEVER
            if (isIdle() && !outputWaits()) readPhase = R_DONE
        }
    }

    /** The earliest deadline running, starting the idle one when the connection has just become idle. */
    private fun wake(): Next {
        if (pausedAt != NEVER) return Next.Idle
        if (isIdle()) {
            if (idleDeadline == NEVER) idleDeadline = after(idleNanos)
        } else {
            idleDeadline = NEVER
        }
        val at = minOf(minOf(headDeadline, contentDeadline), minOf(leftDeadline, idleDeadline))
        return if (at == NEVER) Next.Idle else Next.wakeAt(Nanos(at))
    }

    /** No request is being read or answered, and none has begun to arrive. */
    private fun isIdle(): Boolean = readPhase == R_HEAD && first == next && reading == NO && headDeadline == NEVER

    /** A reading [nanos] after now, or [NEVER]. */
    private fun after(nanos: Long): Long = if (nanos == NEVER || nanos > NEVER - nowRaw) NEVER else nowRaw + nanos

    // ── outbound ─────────────────────────────────────────────────────────────────────────────────────────────────

    /** The slot of [exchange] when it may still be answered; -1 when the connection writes no more responses. */
    private fun answerable(exchange: H1Exchange): Int {
        val seq = exchange.sequence
        if (seq < 0 || seq >= next) throw UnknownExchange(exchange)
        if (conn != C_OPEN) return -1
        if (seq < first) throw AlreadyAnswered(exchange)
        val slot = slotOf(seq)
        val flags = slotFlags[slot]
        if (flags and F_SERVER_ERROR != 0) return -1
        if (flags and F_ANSWERED != 0) throw AlreadyAnswered(exchange)
        return slot
    }

    /** Exchange [first]'s response is written whole. Answers [STOPPED] when the connection finished after it. */
    private fun responseDone(
        slot: Int,
        out: Outlet,
    ): Int {
        val flags = slotFlags[slot] or F_RESP_DONE
        slotFlags[slot] = flags
        writePhase = W_WAIT
        dropPending()
        slotHead[slot] = NoResponse
        slotContent[slot] = MessageContent.None
        first++
        val events = slotEvents[slot]
        // One this side answered for the handler (a request that could not be read on) is not the handler's response.
        if (events is H1AnswerEvents && flags and F_SERVER_ERROR == 0) events.answerWritten()
        if (flags and F_REQ_DONE != 0) retire(slot, if (flags and F_REQ_FAILED != 0) failure else End.WeFinished)
        answeredLeavesRest(first - 1)
        if (closesAfter == YES) {
            closesAfter = NO
            if (reading == YES && readSeq == first - 1 && flags and (F_EXPECT or F_CONTINUE_SENT) != F_EXPECT) {
                // Its own content is still arriving and will come: read it to its end, then finish, so the content is
                // whole and no unread byte turns the close into a reset (RFC 9112 §9.6).
                stopAfterContent = YES
                return GOING
            }
            finishConnection(out)
            return STOPPED
        }
        if (readPhase == R_AWAIT && first == next) {
            readPhase = if (stopAfterContent == YES || (awaitFinished == YES && heldUnread == NO)) R_DONE else R_HEAD
        }
        return GOING
    }

    // The piece a full link left with us: whoever lent it waits to have it back.
    private fun dropPending() {
        if (hasPending != NO) byteSegmentsOf(pending).close()
        hasPending = NO
        pending = 0L
    }

    private fun switchNow(
        slot: Int,
        out: Outlet,
        now: Nanos,
    ): Next {
        val then = slotThen[slot]
        slotThen[slot] = NoMachine
        slotHead[slot] = NoResponse
        slotFlags[slot] = slotFlags[slot] or F_RESP_DONE
        first++
        val events = slotEvents[slot]
        if (events is H1AnswerEvents) events.answerWritten()
        above = then
        conn = C_SWITCHED
        retire(slot, End.WeFinished)
        val opened = then.onFlush(out, now)
        if (heldUnread == YES) {
            // Bytes that arrived before the switch are the new protocol's: re-offered to it (the finish, if read, after).
            heldUnread = NO
            return opened.fold({ Next.Reoffer }, { Next.Reoffer }, { Next.Reoffer }, { opened })
        }
        // The peer's finish arrived while the switch was undecided, with no byte after the request: passed on alone.
        if (awaitFinished == YES) {
            awaitFinished = NO
            then.onBytes(NoBytes, Mark.Finished, now).fold({}, {}, {}, {})
        }
        return opened
    }

    /** Our orderly end: no request is read after it, and the requests read but not answered end with the link. */
    private fun finishConnection(out: Outlet) {
        out.cut(Mark.Finished)
        conn = C_CLOSED
        idleDeadline = after(idleNanos)
        readPhase = R_DONE
        if (reading == YES) {
            reading = NO
            val slot = slotOf(readSeq)
            slotFlags[slot] = slotFlags[slot] or F_REQ_DONE
            val events = readEvents
            readEvents = NoRequestEvents
            events.contentEnded(End.WeFinished, Fields.Empty)
            if (readSeq < first) retire(slot, End.WeFinished)
        }
    }

    private fun retire(
        slot: Int,
        end: End,
    ) {
        val events = slotEvents[slot]
        slotEvents[slot] = NoRequestEvents
        slotFlags[slot] = 0
        slotHead[slot] = NoResponse
        slotContent[slot] = MessageContent.None
        slotThen[slot] = NoMachine
        events.ended(end)
    }

    private fun slotOf(seq: Long): Int = (seq % ring).toInt()

    private fun offerPiece(piece: ByteSegments): Put {
        if (hasPending != NO || writePhase != W_CONTENT) return Put.Full
        val n = piece.size.inWholeBytes.toInt()
        if (outFraming != OUT_CHUNKED) {
            if (outFraming == OUT_LENGTH && offered + n > declared) throw ContentLengthMismatch.Passed(declared, offered + n)
            if (n == 0) return Put.Taken.also { piece.close() }
            if (out.link(piece, Mark.None) == Put.Full) return Put.Full
            offered += n
            return Put.Taken
        }
        if (n == 0) return Put.Taken.also { piece.close() }
        val room = out.buffer()
        if (room.remaining() < chunkEndOwed * 2 + H1Writer.chunkSizeLineSize(n.toLong().bytes)) return Put.Full
        if (chunkEndOwed != 0) H1Writer.writeChunkEnd(room).discard()
        H1Writer.writeChunkSizeLine(n.toLong(), room).discard()
        chunkEndOwed = 1
        // The size line is out, so the piece is the connection's now; a link without room waits for the next flush.
        if (out.link(piece, Mark.None) == Put.Full) {
            pending = handleOf(piece)
            hasPending = YES
        }
        return Put.Taken
    }

    private fun offerFinish(trailers: Fields): Put {
        if (hasPending != NO || writePhase != W_CONTENT) return Put.Full
        if (outFraming != OUT_CHUNKED) {
            if (trailers.size > 0) throw TrailersNeedChunked()
            if (outFraming == OUT_LENGTH && offered != declared) throw ContentLengthMismatch.of(declared, offered)
            writePhase = W_DONE
            return Put.Taken
        }
        val room = out.buffer()
        val size = chunkEndOwed * 2 + H1Writer.lastChunkSize(trailers)
        if (room.remaining() < size) {
            if (H1Writer.linkLarge(size, memory, out) { writeEnd(trailers, it) } == Put.Full) return Put.Full
        } else {
            writeEnd(trailers, room)
        }
        chunkEndOwed = 0
        writePhase = W_DONE
        return Put.Taken
    }

    private fun writeEnd(
        trailers: Fields,
        into: WriteBuffer,
    ) {
        if (chunkEndOwed != 0) H1Writer.writeChunkEnd(into).discard()
        H1Writer.writeLastChunk(trailers, into).discard()
    }

    private companion object {
        const val NO_EXCHANGE = -1L

        /** A deadline that is to be counted from the next reading of the clock. */
        const val FROM_NOW = -1L

        val ServerError = ResponseHead(Status.InternalServerError, HttpVersion.Http11, Fields.Empty)
        val ABORT = EndCode.None
        const val CHUNKED = "chunked"
        const val CONTINUE = "100-continue"
        const val CR = 0x0D
        const val LF = 0x0A

        const val NO = 0
        const val YES = 1

        // Read phases.
        const val R_HEAD = 0
        const val R_LENGTH = 1
        const val R_CHUNKED = 2
        const val R_AWAIT = 3 // after a request that may switch protocols, until it is answered
        const val R_DONE = 4 // no request is read any more

        // Write phases of exchange `first`.
        const val W_WAIT = 0
        const val W_CONTENT = 1
        const val W_DONE = 2

        // Response framing, as decided when it was given.
        const val OUT_NONE = 0
        const val OUT_LENGTH = 1
        const val OUT_LENGTH_ADDED = 2 // no content and no framing field: content-length: 0 is added
        const val OUT_CHUNKED = 3
        const val OUT_CHUNKED_ADDED = 4
        const val OUT_UNTIL_CLOSE = 5
        const val OUT_SWITCH = 6
        const val OUT_LENGTH_KNOWN = 7 // content of a length the caller told and the head does not say: it is added

        // Exchange flags.
        const val F_REQ_CLOSE = 1
        const val F_HTTP10 = 1 shl 1
        const val F_KEEP_ALIVE_10 = 1 shl 2
        const val F_EXPECT = 1 shl 3
        const val F_CONTINUE_SENT = 1 shl 4
        const val F_MAY_SWITCH = 1 shl 5
        const val F_ANSWERED = 1 shl 6
        const val F_REQ_DONE = 1 shl 7
        const val F_RESP_DONE = 1 shl 8
        const val F_REQ_FAILED = 1 shl 9
        const val F_SERVER_ERROR = 1 shl 10
        const val F_RESP_CLOSES = 1 shl 11
        const val F_RESP_CONNECTION = 1 shl 12
        const val F_DROP_CONTENT = 1 shl 13
        const val F_CONTINUE_WANTED = 1 shl 14

        // Connection states.
        const val C_OPEN = 0
        const val C_CLOSED = 1
        const val C_FAILED = 2
        const val C_SWITCHED = 3
        const val C_ENDED = 4

        const val F_NONE = 0
        const val F_REJECTED = 1
        const val F_ABORTED = 2

        const val STEP_MORE = 0
        const val STEP_ON = 1
        const val STEP_DONE = 2
        const val STEP_STOP = 3

        const val GOING = 0
        const val STOPPED = 1

        val NoResponse: ResponseHead = ResponseHead(Status.Ok, HttpVersion.Http11, Fields.Empty)

        /** No deadline: a reading the clock never reaches. */
        const val NEVER = Long.MAX_VALUE

        fun Put.discard() = Unit

        fun Int.discardStep() = Unit

        fun nanosOf(wait: kotlin.time.Duration): Long = if (wait.isInfinite()) NEVER else wait.inWholeNanoseconds
    }
}

private object NoRequestEvents : RequestEvents {
    override fun piece(content: ByteSegments) = content.close()

    override fun contentEnded(
        end: End,
        trailers: Fields,
    ) = Unit

    override fun ended(end: End) = Unit
}
