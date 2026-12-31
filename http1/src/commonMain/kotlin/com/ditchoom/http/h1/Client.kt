@file:OptIn(
    com.ditchoom.buffer.InternalBufferApi::class,
    InternalHttpApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
    com.ditchoom.sansio.InternalSansIoApi::class,
)

package com.ditchoom.http.h1

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.byteSegmentsOf
import com.ditchoom.buffer.pool.handleOf
import com.ditchoom.http.ClientLane
import com.ditchoom.http.ContentLength
import com.ditchoom.http.ContentLengthMismatch
import com.ditchoom.http.ContentOutlet
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.FieldHiding
import com.ditchoom.http.FieldNames
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.HttpWatch
import com.ditchoom.http.InternalHttpApi
import com.ditchoom.http.LaneStart
import com.ditchoom.http.MessageContent
import com.ditchoom.http.Method
import com.ditchoom.http.NoExchangeOutlet
import com.ditchoom.http.ReceivedHead
import com.ditchoom.http.RequestHead
import com.ditchoom.http.ResponseEvents
import com.ditchoom.http.Scan
import com.ditchoom.http.Syntax
import com.ditchoom.http.count
import com.ditchoom.http.forEachListElement
import com.ditchoom.http.nameIs
import com.ditchoom.http.stopsRequestContent
import com.ditchoom.http.targetOf
import com.ditchoom.http.tell
import com.ditchoom.http.valueBytes
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FrameKind
import com.ditchoom.sansio.CloseAsker
import com.ditchoom.sansio.CloseWaits
import com.ditchoom.sansio.Credit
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
import com.ditchoom.sansio.after
import com.ditchoom.sansio.asEnd

/** The parts of an HTTP/1.1 message a truncation names ([End.Truncated.at]). */
@ExperimentalHttpApi
public object H1Frame {
    /**
     * A head: a request's, or a response's with the interim heads before it. Its `expectedBytes` is the least it still
     * needed: one more.
     */
    public val Head: FrameKind = FrameKind(0x4831_0001)

    /** Content framed by Content-Length: `expectedBytes` is the head plus that length. */
    public val Content: FrameKind = FrameKind(0x4831_0002)

    /** Chunked content: `expectedBytes` is the least it still needed: one more. */
    public val Chunked: FrameKind = FrameKind(0x4831_0003)
}

/**
 * The client role of one HTTP/1.1 connection, a sans-io [Machine]: one exchange at a time (RFC 9112 §9.3, no
 * pipelining), the connection kept for the next one unless either side asked to close. Its commands run on the lane
 * (from an operation's `run`); they only record what is owed, and [onFlush] writes it.
 *
 * - [send] begins an exchange; its request content is pulled from [MessageContent] as room allows, framed by the
 *   head's Content-Length or chunked (`transfer-encoding: chunked` is added when the head declares neither). A head
 *   with `Expect: 100-continue` holds its content until the interim 100 or [H1Settings.continueWait]. A
 *   final response in place of the 100 ends the wait the other way: nothing asks for the content (RFC 9110 §10.1.1), so it is
 *   not sent and the connection closes after the response, as for an error status while content goes out (RFC 9112 §9.5, §9.6).
 * - The response goes to [ResponseEvents]: interim heads, the final head, its content as kept pieces (no copy; holding
 *   them is the backpressure), then the end. HEAD, 1xx, 204 and 304 responses have no content (RFC 9112 §6.3).
 * - [upgrade] begins an exchange that may switch protocols (an Upgrade field, or CONNECT): on 101, or 2xx to CONNECT,
 *   every later byte and call goes to the machine it was given, which opens at the next flush.
 * - A response byte with no request written to answer is [H1Violation.UnexpectedResponse]: never attributed to the
 *   next request. Any failure is sticky and ends the connection.
 *
 * Steady state allocates nothing: a head written from a [com.ditchoom.http.FieldList], a response read in place.
 */
@ExperimentalHttpApi
public class H1Client(
    settings: H1Settings,
    /** Where a request head larger than the room a link's output lends is built, and linked whole. */
    private val memory: BufferFactory,
    /** Whether this connection tells facts, and as which link: [HttpWatch.Off] unless its transport's config observes [Http1]. */
    private val watch: HttpWatch = HttpWatch.Off,
    /** What a recording of this connection has in the place of secret fields: [FieldHiding.Off] unless it is recorded. */
    private val hiding: FieldHiding = FieldHiding.Off,
) : Machine,
    ClientLane,
    H1Calls {
    private val parser = ResponseParser(settings.headLimits)
    private val chunks = ChunkedDecoder(settings.headLimits)
    private val continueWait = settings.continueWait

    // ── the exchange in flight ───────────────────────────────────────────────────────────────────────────────────
    private var request: RequestHead = NoRequest.head
    private var method: Method = Method.Get
    private var content: MessageContent = MessageContent.None
    private var events: ResponseEvents<ReceivedResponse> = NoEvents
    private var above: Machine = NoMachine
    private var switching = SWITCH_NONE

    // What the delivery that carried the switching head ended with, for the machine above: the mark, and the bytes
    // after the head that it ends. The mark is offered once, so it is passed on with the held bytes, or alone.
    private var switchMark: Mark = Mark.None
    private var switchUnread = 0
    private var requestPhase = R_NONE
    private var responsePhase = S_NONE
    private var outFraming = OUT_NONE
    private var addedLine = H1Writer.NO_LINE
    private var expects = EXPECT_NONE
    private var continueAt = 0L
    private var declared = 0L
    private var offered = 0L
    private var headOut = false

    // A request head larger than any room, built whole and written in parts: what is left of it, and where in it the secrets lie (from, until, ...).
    private var headLeft: ReadBuffer = ReadBuffer.EMPTY_BUFFER
    private var headSecrets: List<Int> = NO_SPANS
    private var chunkEndOwed = 0

    // The handle of the piece a full link left with us after its chunk size line went out: owned, closed when it is gone.
    private var pending = 0L
    private var hasPending = 0
    private var requestCloses = KEEP
    private var responseCloses = KEEP
    private var responseBytes = 0L
    private var heard = NOT_ONE_BYTE
    private var bodyLeft = 0L
    private var expectedTotal = 0L

    // ── the connection ───────────────────────────────────────────────────────────────────────────────────────────
    private var conn = C_OPEN
    private var failure: End = End.WeFinished
    private var out: Outlet = NoOutlet

    private val contentOutlet =
        object : ContentOutlet {
            override fun piece(piece: ByteSegments): Put = offerPiece(piece)

            override fun finish(trailers: Fields): Put = offerFinish(trailers)
        }

    /**
     * Begins an exchange of [request] with [content] ([MessageContent.None] for none), its response to [events].
     * [Begun.Busy] while another exchange is in flight; [Begun.Closed] once the connection takes no more.
     *
     * @throws UpgradeMismatch when [request] may switch protocols (CONNECT, or an Upgrade field): use [upgrade].
     * @throws ContentFramingMismatch when [request]'s framing fields and [content] disagree.
     */
    override fun send(
        request: RequestHead,
        content: MessageContent,
        events: ResponseEvents<ReceivedResponse>,
    ): Begun = begin(request, content, events, NoMachine, SWITCH_NONE)

    /**
     * As [send], for a request that may switch protocols (an Upgrade field, or CONNECT). On the switch [events] get the
     * 101 (or 2xx) head and [End.PeerFinished], and [then] gets every later byte and call,
     * opening at the next flush. Any other final response is an ordinary exchange, and [then] is never called.
     *
     * @throws UpgradeMismatch when [request] cannot switch.
     * @throws ContentFramingMismatch when [request]'s framing fields and [content] disagree.
     */
    public fun upgrade(
        request: RequestHead,
        content: MessageContent,
        events: ResponseEvents<ReceivedResponse>,
        then: Machine,
    ): Begun = begin(request, content, events, then, SWITCH_ASKED)

    override val version: HttpVersion get() = HttpVersion.Http11

    override fun start(
        request: RequestHead,
        content: MessageContent,
        events: ResponseEvents<ReceivedHead>,
    ): LaneStart =
        when (send(request, content, events)) {
            Begun.Started -> LaneStart.Started
            Begun.Busy -> LaneStart.Busy
            else -> LaneStart.Closed
        }

    /**
     * What [send] would answer now, starting nothing. On the lane, inside [ResponseEvents.ended] it is the reuse verdict:
     * [Begun.Started] when the connection may carry the next exchange (the response was read to its framing end and
     * neither side asked to close), [Begun.Closed] when it may not.
     */
    override fun readiness(): Begun =
        when {
            conn != C_OPEN -> Begun.Closed
            responsePhase != S_NONE -> Begun.Busy
            else -> Begun.Started
        }

    /** Whether the head of the last exchange's request went to the link: read on the lane, valid from [send] until the next [send]. */
    override fun requestHeadSent(): Boolean = headOut

    /** Whether any byte of a response to the last exchange came, an interim head's or half a head's too: read on the lane, valid from [send] until the next [send]. */
    override fun responseBegan(): Boolean = heard == SOME_BYTES

    /** How many request content bytes the connection took for the last exchange: read on the lane, valid from [send] until the next [send]. */
    override fun requestContentSent(): Long = offered

    /** Closes the connection in order: now when idle, else once the exchange in flight ends. */
    public fun close(by: CloseAsker = CloseAsker.App) {
        if (conn != C_OPEN) return
        val inFlight = responsePhase != S_NONE
        watch.tell(Http1, Level.Info) { link -> H1CloseAsked(link, by, if (inFlight) CloseWaits.ExchangeInFlight else CloseWaits.Nothing) }
        if (responsePhase == S_NONE) conn = C_CLOSE_OWED else requestCloses = CLOSE
    }

    /**
     * How the connection ended, given [link], the end its link reported: a failure this side recorded (a violation, a
     * truncation, a bound passed) when there was one, else [link] itself. What a session's `verdict` answers.
     */
    override fun verdict(link: Failure): Failure = if (conn == C_FAILED || conn == C_ENDED_FAILED) failure else link

    override fun onBytes(
        input: Inlet,
        mark: Mark,
        now: Nanos,
    ): Want {
        val want = read(input, mark, now)
        if (hiding is FieldHiding.On && conn == C_FAILED) hiding.hideUnread(input)
        return want
    }

    private fun read(
        input: Inlet,
        mark: Mark,
        now: Nanos,
    ): Want {
        if (conn == C_SWITCHED) {
            val carried = switchMark
            switchMark = Mark.None
            return above.onBytes(input, if (mark == Mark.None) carried else mark, now)
        }
        if (conn == C_SWITCH_OWED) return Want.Hold
        if (conn == C_FAILED) return Want.stop(ABORT)
        val b = input.bytes
        while (true) {
            when (responsePhase) {
                S_NONE -> {
                    if (b.hasRemaining()) return fail(violation(V.UNEXPECTED_RESPONSE))
                    break
                }
                S_HEAD -> {
                    if (requestPhase == R_HEAD) {
                        if (b.hasRemaining()) return fail(violation(V.UNEXPECTED_RESPONSE))
                        break
                    }
                    val at = b.position()
                    if (b.hasRemaining()) heard = SOME_BYTES
                    if (hiding is FieldHiding.On) hiding.hideHead(input, at)
                    val step =
                        parser.parse(b, method, { STEP_MORE }, { head ->
                            responseBytes += b.position() - at
                            onHead(head)
                        }, { failed -> return fail(failed) })
                    if (step == STEP_MORE) break
                    if (step == STEP_FAILED) return Want.stop(ABORT)
                    if (step == STEP_SWITCH) {
                        switchMark = mark
                        switchUnread = b.remaining()
                        return Want.Hold
                    }
                }
                S_LENGTH -> {
                    val n = if (bodyLeft < b.remaining()) bodyLeft.toInt() else b.remaining()
                    if (n == 0) break
                    events.piece(input.keepForReader(n))
                    responseBytes += n
                    bodyLeft -= n
                    if (bodyLeft == 0L) complete(Fields.Empty)
                }
                S_CHUNKED -> {
                    val at = b.position()
                    val step =
                        chunks.decode(b, { length ->
                            events.piece(input.keepForReader(length))
                            STEP_ON
                        }, { STEP_MORE }, { _ -> STEP_DONE }, { failed -> return fail(failed) })
                    responseBytes += b.position() - at
                    if (hiding is FieldHiding.On && chunks.trailersAt >= 0) hiding.hideHead(input, chunks.trailersAt)
                    if (step == STEP_MORE) break
                    if (step == STEP_DONE) complete(chunks.trailers.fields)
                }
                else -> {
                    val n = b.remaining()
                    if (n == 0) break
                    events.piece(input.keepForReader(n))
                    responseBytes += n
                }
            }
        }
        if (mark == Mark.Finished) return peerFinished(b.remaining().toLong())
        return Want.More
    }

    override fun onFlush(
        out: Outlet,
        now: Nanos,
    ): Next {
        when (conn) {
            C_SWITCH_OWED -> {
                conn = C_SWITCHED
                val next = above.onFlush(out, now)
                if (switchMark != Mark.None && switchUnread == 0) {
                    // Nothing is held to offer the mark with: it goes alone, once the machine above has opened.
                    val ended = switchMark
                    switchMark = Mark.None
                    above.onBytes(NoBytes, ended, now).fold({}, {}, {}, {})
                }
                return next
            }
            C_SWITCHED -> return above.onFlush(out, now)
            C_FAILED -> return Next.abort(ABORT)
            C_OPEN, C_CLOSE_OWED -> Unit
            else -> return Next.Idle
        }
        var next = Next.Idle
        if (requestPhase == R_HEAD) {
            if (!writeHead(out)) return next
            headOut = true
            requestPhase =
                when {
                    content === MessageContent.None -> R_DONE
                    expects == EXPECT_CONTINUE -> {
                        continueAt = now.after(continueWait).raw
                        R_CONTINUE
                    }
                    else -> R_CONTENT
                }
        }
        if (requestPhase == R_CONTINUE) {
            if (now.raw >= continueAt) requestPhase = R_CONTENT else next = Next.wakeAt(Nanos(continueAt))
        }
        if (requestPhase == R_CONTENT) {
            this.out = out
            if (hasPending == 0 || out.link(byteSegmentsOf(pending), Mark.None) == Put.Taken) {
                hasPending = 0
                pending = 0L
                content.writeTo(contentOutlet)
            }
            this.out = NoOutlet
        }
        if (conn == C_CLOSE_OWED && (requestPhase == R_NONE || requestPhase == R_DONE)) {
            out.cut(Mark.Finished)
            conn = C_CLOSED
        }
        return next
    }

    /**
     * Writes the request head; true once all of it is out. One larger than the room a link's output ever lends is built in [memory] and goes out
     * in the room each flush has, with the places of secret fields told as they are written, so a recording hides them as for a small head.
     */
    private fun writeHead(out: Outlet): Boolean {
        if (headLeft === ReadBuffer.EMPTY_BUFFER) {
            val w = out.buffer()
            val from = w.position()
            if (H1Writer.writeRequest(request, addedLine, w) == Put.Taken) {
                if (hiding is FieldHiding.On) {
                    hiding.hideLines(
                        request.fields,
                        from + H1Writer.lineSize(request),
                    ) { a, b -> out.wroteSecret(a, b) }
                }
                return true
            }
            val size = H1Writer.size(request) + H1Writer.addedSize(addedLine)
            if (size < H1Writer.LARGE) return false
            val whole = memory.allocate(size.bytes)
            H1Writer.writeRequest(request, addedLine, whole).discard()
            whole.resetForRead()
            headLeft = whole
            if (hiding is FieldHiding.On) {
                val spans = ArrayList<Int>(0)
                hiding.hideLines(request.fields, H1Writer.lineSize(request)) { a, b ->
                    spans.add(a)
                    spans.add(b)
                }
                headSecrets = spans
            }
        }
        val room = out.buffer()
        val n = minOf(room.remaining(), headLeft.remaining())
        if (n == 0) return false
        val at = room.position()
        val first = headLeft.position()
        room.write(headLeft, first, n)
        headLeft.position(first + n)
        for (i in headSecrets.indices step 2) {
            val a = maxOf(headSecrets[i], first)
            val b = minOf(headSecrets[i + 1], first + n)
            if (a < b) out.wroteSecret(at + a - first, at + b - first)
        }
        if (headLeft.hasRemaining()) return false
        dropHead()
        return true
    }

    /** What is left of a large head goes back to where it came from. */
    private fun dropHead() {
        if (headLeft !== ReadBuffer.EMPTY_BUFFER) headLeft.freeIfNeeded()
        headLeft = ReadBuffer.EMPTY_BUFFER
        headSecrets = NO_SPANS
    }

    override fun onEnd(
        end: Failure,
        now: Nanos,
    ) {
        if (conn == C_SWITCHED || conn == C_SWITCH_OWED) {
            conn = C_ENDED
            above.onEnd(end, now)
            return
        }
        conn = if (conn == C_FAILED) C_ENDED_FAILED else C_ENDED
        dropHead()
        if (responsePhase != S_NONE) endExchange(cutBy(end), Fields.Empty)
    }

    override fun toString(): String = "H1Client(conn=$conn, request=$requestPhase, response=$responsePhase)"

    // ── inbound ──────────────────────────────────────────────────────────────────────────────────────────────────

    private fun onHead(head: ReceivedResponse): Int {
        val code = head.status.code
        if (code == 101 && switching != SWITCH_ASKED) return failStep(violation(V.UNREQUESTED_SWITCH))
        if (code in 100..199 && code != 101) {
            watch.tell(Http1, Level.Debug) { link -> H1Interim(link, code) }
            events.head(head)
            if (code == 100 && requestPhase == R_CONTINUE) requestPhase = R_CONTENT
            return STEP_ON
        }
        watch.tell(Http1, Level.Info) { link ->
            H1Responded(
                link,
                code,
                head.framing.fold(
                    none = { H1Framing.None },
                    length = { H1Framing.Length },
                    chunked = { H1Framing.Chunked },
                    untilClose = { H1Framing.UntilClose },
                    switched = { H1Framing.Switched },
                ),
                if (head.persistence == Persistence.Close) H1Persistence.Close else H1Persistence.KeepAlive,
            )
        }
        events.head(head)
        // An error status stops content that is going out; any final answer instead of the 100 ends the wait with no content sent.
        if (stopsRequestContent(code) || (requestPhase == R_CONTINUE && code != 101)) stopContent()
        responseCloses = if (head.persistence == Persistence.Close) CLOSE else KEEP
        return head.framing.fold(
            none = {
                complete(Fields.Empty)
                STEP_ON
            },
            length = { count ->
                val bytes = count.inWholeBytes
                if (bytes == 0L) {
                    complete(Fields.Empty)
                } else {
                    bodyLeft = bytes
                    expectedTotal = responseBytes + bytes
                    responsePhase = S_LENGTH
                }
                STEP_ON
            },
            chunked = {
                responsePhase = S_CHUNKED
                STEP_ON
            },
            untilClose = {
                responsePhase = S_UNTIL_CLOSE
                STEP_ON
            },
            switched = {
                if (switching != SWITCH_ASKED) return failStep(violation(V.UNREQUESTED_SWITCH))
                // What was not written of the request is the switched protocol's to send: it is dropped here.
                requestPhase = R_NONE
                conn = C_SWITCH_OWED
                endExchange(End.PeerFinished, Fields.Empty)
                STEP_SWITCH
            },
        )
    }

    /**
     * An error status came while the request content was going out (RFC 9112 §9.5): no more of it is written, and the connection closes
     * once the response has been read whole, because the request's framing is incomplete. Content already all in the output is left
     * to finish: nothing is left to stop, and the connection is judged as for any other response.
     */
    private fun stopContent() {
        if (requestPhase != R_CONTINUE && requestPhase != R_CONTENT) return
        if (contentAllOut()) return
        requestPhase = R_STOPPED
        requestCloses = CLOSE
        if (hasPending != 0) byteSegmentsOf(pending).close()
        hasPending = 0
        pending = 0L
    }

    // Every byte the request's Content-Length declared is in the output: the framing is complete whether or not the sender has said it is done.
    private fun contentAllOut(): Boolean = outFraming == OUT_LENGTH && offered == declared && hasPending == 0

    private fun peerFinished(unread: Long): Want {
        when (responsePhase) {
            S_NONE -> if (conn == C_OPEN) conn = C_CLOSE_OWED
            S_UNTIL_CLOSE -> {
                // The server's finish is what ended it: the connection carries no other exchange.
                if (conn == C_OPEN) conn = C_CLOSE_OWED
                complete(Fields.Empty)
            }
            S_HEAD ->
                if (responseBytes + unread == 0L) {
                    // A boundary: the connection ended in order, the request was never answered.
                    endExchange(End.Truncated(H1Frame.Head, 1, 0), Fields.Empty)
                    if (conn == C_OPEN) conn = C_CLOSE_OWED
                } else {
                    return fail(truncated(unread))
                }
            else -> return fail(truncated(unread))
        }
        return Want.More
    }

    /** The response in flight ended short of its framing, [unread] bytes of it never parsed. */
    private fun truncated(unread: Long): End.Truncated {
        val received = responseBytes + unread
        return when (responsePhase) {
            S_LENGTH -> End.Truncated(H1Frame.Content, expectedTotal, responseBytes)
            S_CHUNKED -> End.Truncated(H1Frame.Chunked, received + 1, received)
            else -> End.Truncated(H1Frame.Head, received + 1, received)
        }
    }

    /** How the link's [end] ends the response in flight: one that ended in order is whole only when the link's end is its end. */
    private fun cutBy(end: Failure): End = if (end == End.PeerFinished && responsePhase != S_UNTIL_CLOSE) truncated(0) else end.asEnd()

    /** The response was read whole: the exchange ends with its [trailers]; the connection closes if either side asked. */
    private fun complete(trailers: Fields) {
        if (!(requestPhase == R_DONE || (requestPhase == R_CONTENT && contentAllOut())) ||
            responseCloses == CLOSE ||
            requestCloses == CLOSE
        ) {
            if (conn == C_OPEN) conn = C_CLOSE_OWED
        }
        endExchange(End.PeerFinished, trailers)
    }

    private fun endExchange(
        end: End,
        trailers: Fields,
    ) {
        val to = events
        watch.tell(Http1, Level.Warning) { link -> H1ExchangeEnded(link, outcomeOf(end), responseBytes.bytes, thenOf()) }
        responsePhase = S_NONE
        requestPhase = R_NONE
        events = NoEvents
        content = MessageContent.None
        if (conn != C_SWITCH_OWED) above = NoMachine
        request = NoRequest.head
        dropHead()
        if (hasPending != 0) byteSegmentsOf(pending).close()
        hasPending = 0
        pending = 0L
        to.ended(end, trailers)
    }

    // How [end] ends the exchange in flight, for the fact told about it.
    private fun outcomeOf(end: End): H1Outcome =
        when {
            end != End.PeerFinished -> H1Outcome.Cut(end)
            conn == C_SWITCH_OWED -> H1Outcome.Switched
            responsePhase == S_UNTIL_CLOSE -> H1Outcome.WholeByClose
            else -> H1Outcome.Whole
        }

    // What becomes of the connection, for the fact told when its exchange ends; read before the exchange's state is cleared.
    private fun thenOf(): H1Then =
        when (conn) {
            C_OPEN -> H1Then.Reusable
            C_FAILED, C_ENDED_FAILED -> H1Then.Closing(H1CloseReason.Failed)
            C_ENDED -> H1Then.Closing(H1CloseReason.LinkEnded)
            C_SWITCH_OWED, C_SWITCHED -> H1Then.Closing(H1CloseReason.Switched)
            else ->
                H1Then.Closing(
                    when {
                        responsePhase == S_UNTIL_CLOSE -> H1CloseReason.UntilClose
                        responseCloses == CLOSE -> H1CloseReason.ResponseAsked
                        requestCloses == CLOSE -> H1CloseReason.RequestAsked
                        else -> H1CloseReason.RequestUnfinished
                    },
                )
        }

    private fun failStep(failed: End.Broke): Int {
        fail(failed)
        return STEP_FAILED
    }

    private fun fail(failed: End.Broke): Want {
        watch.tell(Http1, Level.Problem) { link -> H1Refused(link, failed) }
        failure = failed
        conn = C_FAILED
        if (responsePhase != S_NONE) endExchange(failed, Fields.Empty)
        return Want.stop(ABORT)
    }

    // ── outbound ─────────────────────────────────────────────────────────────────────────────────────────────────

    private fun begin(
        head: RequestHead,
        body: MessageContent,
        to: ResponseEvents<ReceivedResponse>,
        then: Machine,
        asked: Int,
    ): Begun {
        if (conn != C_OPEN) return Begun.Closed
        if (responsePhase != S_NONE) return Begun.Busy
        val fields = head.fields
        val mayUpgrade = head.method == Method.Connect || fields.count(FieldNames.Upgrade) > 0
        if (mayUpgrade != (asked == SWITCH_ASKED)) throw UpgradeMismatch()
        var lengths = 0
        var codings = 0
        var length = -1L
        var chunkedOnly = 0
        var expectContinue = EXPECT_NONE
        var asks = ConnectionAsk.Nothing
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
                fields.nameIs(i, FieldNames.Expect) ->
                    if (fields.valueBytes(i) { b, from, to -> tokenIs(b, from, to, CONTINUE) }) expectContinue = EXPECT_CONTINUE
                fields.nameIs(i, FieldNames.Connection) -> asks = asks and connectionAsk(fields, i)
            }
        }
        val framing: Int
        var added = H1Writer.NO_LINE
        // RFC 9110 §9.3.6: a CONNECT request has no content, so none is sent and no length or coding is declared.
        if (head.method == Method.Connect && (body !== MessageContent.None || lengths > 0 || codings > 0)) throw ContentFramingMismatch()
        if (body === MessageContent.None) {
            if (codings > 0 || length > 0) throw ContentFramingMismatch()
            framing = OUT_NONE
        } else if (codings > 0) {
            if (lengths > 0 || codings != 1 || chunkedOnly != 1 || head.version.minor == 0) throw ContentFramingMismatch()
            framing = OUT_CHUNKED
        } else if (lengths > 0) {
            framing = OUT_LENGTH
        } else {
            if (head.version.minor == 0) throw ContentFramingMismatch()
            framing = OUT_CHUNKED
            added = H1Writer.CHUNKED_LINE
        }
        watch.tell(Http1, Level.Info) { link -> H1RequestSent(link, targetOf(head)) }
        request = head
        method = head.method
        content = body
        events = to
        above = then
        switching = asked
        outFraming = framing
        addedLine = added
        expects = expectContinue
        declared = if (framing == OUT_LENGTH) length else 0
        offered = 0
        headOut = false
        chunkEndOwed = 0
        requestCloses =
            when (asks) {
                ConnectionAsk.Close -> CLOSE
                ConnectionAsk.KeepAlive -> KEEP
                ConnectionAsk.Nothing -> if (head.version.minor == 0) CLOSE else KEEP
            }
        responseCloses = KEEP
        responseBytes = 0
        heard = NOT_ONE_BYTE
        requestPhase = R_HEAD
        responsePhase = S_HEAD
        return Begun.Started
    }

    private fun offerPiece(piece: ByteSegments): Put {
        if (hasPending != 0 || requestPhase != R_CONTENT) return Put.Full
        val n = piece.size.inWholeBytes.toInt()
        if (outFraming == OUT_LENGTH) {
            if (offered + n > declared) throw ContentLengthMismatch.Passed(declared, offered + n)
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
        offered += n
        // The size line is out, so the piece is the connection's now; a link without room waits for the next flush.
        if (out.link(piece, Mark.None) == Put.Full) {
            pending = handleOf(piece)
            hasPending = 1
        }
        return Put.Taken
    }

    private fun offerFinish(trailers: Fields): Put {
        if (hasPending != 0 || requestPhase != R_CONTENT) return Put.Full
        if (outFraming == OUT_LENGTH) {
            if (trailers.size > 0) throw TrailersNeedChunked()
            if (offered != declared) throw ContentLengthMismatch.of(declared, offered)
            requestPhase = R_DONE
            return Put.Taken
        }
        val room = out.buffer()
        if (room.remaining() < chunkEndOwed * 2 + H1Writer.lastChunkSize(trailers)) return Put.Full
        if (chunkEndOwed != 0) H1Writer.writeChunkEnd(room).discard()
        val from = room.position() + LAST_CHUNK_LINE
        H1Writer.writeLastChunk(trailers, room).discard()
        if (hiding is FieldHiding.On) hiding.hideLines(trailers, from) { a, b -> out.wroteSecret(a, b) }
        chunkEndOwed = 0
        requestPhase = R_DONE
        return Put.Taken
    }

    private companion object {
        val ABORT = EndCode.None
        val NO_SPANS: List<Int> = emptyList()
        const val CHUNKED = "chunked"

        /** `0` CR LF. */
        const val LAST_CHUNK_LINE = 3
        const val CONTINUE = "100-continue"

        // Request phases.
        const val R_NONE = 0
        const val R_HEAD = 1
        const val R_CONTINUE = 2
        const val R_CONTENT = 3
        const val R_DONE = 4
        const val R_STOPPED = 5

        // Response phases.
        const val S_NONE = 0
        const val S_HEAD = 1
        const val S_LENGTH = 2
        const val S_CHUNKED = 3
        const val S_UNTIL_CLOSE = 4

        // Connection states.
        const val C_OPEN = 0
        const val C_CLOSE_OWED = 1
        const val C_CLOSED = 2
        const val C_FAILED = 3
        const val C_SWITCH_OWED = 4
        const val C_SWITCHED = 5
        const val C_ENDED = 6
        const val C_ENDED_FAILED = 7

        const val OUT_NONE = 0
        const val OUT_LENGTH = 1
        const val OUT_CHUNKED = 2

        const val SWITCH_NONE = 0
        const val SWITCH_ASKED = 1

        const val EXPECT_NONE = 0
        const val EXPECT_CONTINUE = 1

        const val NOT_ONE_BYTE = 0
        const val SOME_BYTES = 1

        const val KEEP = 0
        const val CLOSE = 1

        const val STEP_MORE = 0
        const val STEP_ON = 1
        const val STEP_DONE = 2
        const val STEP_FAILED = 3
        const val STEP_SWITCH = 4

        fun violation(code: Int): End.Broke = violations[code]

        fun Put.discard() = Unit
    }
}

/**
 * What the Connection lines of one head ask of its connection (RFC 9112 §9.3), weakest first. Lines are joined by [and], which takes the
 * stronger: it never forgets a `close`, whatever the order of the lines.
 */
internal enum class ConnectionAsk {
    Nothing,
    KeepAlive,
    Close,
    ;

    infix fun and(other: ConnectionAsk): ConnectionAsk = if (other > this) other else this
}

/** What the Connection line at [index] of [fields] asks; a value that is not a list closes. */
internal fun connectionAsk(
    fields: Fields,
    index: Int,
): ConnectionAsk = fields.valueBytes(index) { b, from, to -> connectionAsk(b, from, to) }

/** What the Connection value in [b] from [from] to [to] asks; a value that is not a list closes. */
internal fun connectionAsk(
    b: ReadBuffer,
    from: Int,
    to: Int,
): ConnectionAsk {
    var asks = ConnectionAsk.Nothing
    val scan =
        forEachListElement(b, from, to) { start, end ->
            if (tokenIs(b, start, end, "close")) asks = asks and ConnectionAsk.Close
            if (tokenIs(b, start, end, "keep-alive")) asks = asks and ConnectionAsk.KeepAlive
        }
    return if (scan == Scan.Malformed) ConnectionAsk.Close else asks
}

internal fun tokenIs(
    b: ReadBuffer,
    from: Int,
    to: Int,
    token: String,
): Boolean {
    if (to - from != token.length) return false
    for (i in token.indices) if (Syntax.lower(b[from + i].toInt() and 0xFF) != token[i].code) return false
    return true
}

private object NoEvents : ResponseEvents<ReceivedResponse> {
    override fun head(response: ReceivedResponse) = Unit

    override fun piece(content: ByteSegments) = content.close()

    override fun ended(
        end: End,
        trailers: Fields,
    ) = Unit
}

/** A machine asked to keep bytes from a delivery that is only a mark: there are none. */
internal class KeptFromNoBytes : IllegalArgumentException()

/** The bytes of a delivery that is only a mark. */
internal object NoBytes : Inlet {
    override val bytes: ReadBuffer = ReadBuffer.EMPTY_BUFFER

    override fun keep(length: Int): ByteSegments = throw KeptFromNoBytes()

    override fun keep(
        length: Int,
        credit: Credit,
    ): ByteSegments = throw KeptFromNoBytes()
}

internal object NoMachine : Machine {
    override fun onBytes(
        input: Inlet,
        mark: Mark,
        now: Nanos,
    ): Want = Want.More

    override fun onFlush(
        out: Outlet,
        now: Nanos,
    ): Next = Next.Idle

    override fun onEnd(
        end: Failure,
        now: Nanos,
    ) = Unit
}

internal object NoOutlet : Outlet {
    override fun buffer(): com.ditchoom.buffer.WriteBuffer = throw NoExchangeOutlet()

    override fun cut(mark: Mark): Unit = throw NoExchangeOutlet()

    override fun link(
        body: ByteSegments,
        mark: Mark,
    ): Put = throw NoExchangeOutlet()
}

private object NoRequest {
    val head: RequestHead =
        RequestHead(
            Method.Get,
            com.ditchoom.http.RequestTarget.Root,
            com.ditchoom.http.HttpVersion.Http11,
            Fields.Empty,
        )
}
