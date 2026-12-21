@file:OptIn(com.ditchoom.buffer.InternalBufferApi::class, InternalHttpApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.http.h2

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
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
import com.ditchoom.http.FieldList
import com.ditchoom.http.FieldNames
import com.ditchoom.http.HttpLimit
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.HttpWatch
import com.ditchoom.http.InternalHttpApi
import com.ditchoom.http.Method
import com.ditchoom.http.NamedFields
import com.ditchoom.http.ReceivedHead
import com.ditchoom.http.RequestContent
import com.ditchoom.http.RequestHead
import com.ditchoom.http.RequestUnfinished
import com.ditchoom.http.ResponseEvents
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.Scheme
import com.ditchoom.http.Status
import com.ditchoom.http.TargetForm
import com.ditchoom.http.nameIs
import com.ditchoom.http.targetOf
import com.ditchoom.http.tell
import com.ditchoom.http.valueBytes
import com.ditchoom.http.wants
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.LossKind
import com.ditchoom.outcome.PeerReason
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
import com.ditchoom.sansio.Probe
import com.ditchoom.sansio.Put
import com.ditchoom.sansio.Want
import com.ditchoom.sansio.Where
import com.ditchoom.sansio.after
import com.ditchoom.sansio.asEnd
import com.ditchoom.sansio.peerReasonOf
import com.ditchoom.http.h2.H2Link.Companion.CLOSED_CONNECTION
import com.ditchoom.http.h2.H2Link.Companion.CLOSED_NOT
import com.ditchoom.http.h2.H2Link.Companion.CLOSED_STREAM
import com.ditchoom.http.h2.H2Link.Companion.STEP_FAILED
import com.ditchoom.http.h2.H2Link.Companion.STEP_ON
import com.ditchoom.http.h2.H2Wire.DATA
import com.ditchoom.http.h2.H2Wire.END_STREAM
import com.ditchoom.http.h2.H2Wire.FRAME_HEADER
import com.ditchoom.http.h2.H2Wire.HEADERS
import com.ditchoom.http.h2.H2Wire.CONTINUATION
import com.ditchoom.http.h2.H2Wire.END_HEADERS
import com.ditchoom.http.h2.H2Wire.MAX_STREAM_ID
import com.ditchoom.http.h2.H2Wire.MAX_WINDOW
import com.ditchoom.http.h2.H2Wire.PRIORITY
import com.ditchoom.http.h2.H2Wire.PUSH_PROMISE
import com.ditchoom.http.h2.H2Wire.RST_STREAM
import com.ditchoom.http.h2.H2Wire.WINDOW_UPDATE
import com.ditchoom.http.h2.H2Wire.frameHeader
import kotlin.time.Duration.Companion.nanoseconds

/**
 * The client role of one HTTP/2 connection (RFC 9113), a sans-io [Machine] over one ordered byte stream: TLS with
 * ALPN `h2`, or cleartext with prior knowledge (§3.3). How the protocol was chosen is not its concern. Its commands run
 * on the lane (from an operation's `run`); they only record what is owed, and [onFlush] writes it.
 *
 * - [send] opens a stream for a request: its head goes out as HEADERS (HPACK, RFC 7541), its content is pulled from
 *   [RequestContent] as the server's flow-control windows and the link's room allow, as DATA, and its trailers as a
 *   last HEADERS. The response goes to [ResponseEvents]: interim heads, the final head, content as kept pieces (no
 *   copy), then [End.PeerFinished] with its trailers.
 * - Flow control (§5.2, §6.9) follows the caller: a piece's octets are credited back to its stream and the connection
 *   when the caller releases it, or keeps it past its read (`CreditedRun.payCreditNow`, which the release then does not repeat), on any
 *   thread, not when it is handed up. A caller holding one stream's pieces stops
 *   that stream at its window; the others run on. A stream reset or refused with pieces still held gives their
 *   connection credit back at once; a response read whole gives it back as its pieces are released.
 * - Streams run at once up to the server's SETTINGS_MAX_CONCURRENT_STREAMS and [H2Settings.maxConcurrentStreams];
 *   beyond that [send] answers [H2Open.Busy]. Server push is refused (SETTINGS_ENABLE_PUSH = 0).
 * - A GOAWAY ends every stream above its last-stream-id with `End.PeerReset(H2Code.RefusedStream)`: the server
 *   never processed them, so any method may be sent again (§6.8, §8.7). The streams at or below it run to their end;
 *   one the link cuts ends with the link's end, and only the caller can know whether repeating it is safe.
 * - A connection error (§5.4.1) sends GOAWAY with its code, ends every stream with the
 *   [H2Violation] and closes. A stream error (§5.4.2) resets that stream only.
 * - Priority (§5.3) is deprecated by RFC 9113: PRIORITY frames and the HEADERS priority block are read and ignored.
 *
 * Steady state allocates nothing: heads written from a [FieldList] through HPACK into a buffer this connection owns,
 * responses decoded into an arena it owns, content passed by reference, ends made once per connection.
 */
@ExperimentalHttpApi
public class H2Client(
    private val settings: H2Settings,
    /** `:scheme` for an origin-form target: [Scheme.Https] over TLS, [Scheme.Http] over cleartext. */
    private val scheme: Scheme,
    /** Where the connection's own buffers come from: its HPACK tables and arena, its header block, a GOAWAY's text. */
    private val factory: BufferFactory,
    /**
     * Whether this connection tells facts ([Http2]), and as which link. The client never reads a transport's config: whoever
     * builds it passes `HttpWatch.of(transport.watch(), <a link name of its own per connection>)`, as the HTTP/1.1 pool does for
     * each connection it opens. Nothing in the library builds an [H2Client] for an application yet, so until something does,
     * only the builder of a client (a test, a replay's [Http2Protocol]) can switch the facts on; the default tells nothing.
     */
    private val watch: HttpWatch = HttpWatch.Off,
) : Machine,
    Probe {

    // The connection's rules (framing, SETTINGS, PING, GOAWAY, the connection window, HPACK) are the link's; this table is the
    // client's stream rules, which the link asks as it reads and writes.
    private val rules =
        object : H2Streams {
            override fun isIdle(stream: Int): Boolean = stream >= nextId || stream and 1 == 0

            override fun headersStart(stream: Int): Int {
                val slot = find(stream)
                val closed = closedKind(stream, slot)
                return if (closed != CLOSED_NOT) closedFrame(stream, slot, closed) else STEP_ON
            }

            override fun block(
                b: ReadBuffer,
                from: Int,
                to: Int,
                stream: Int,
                flags: Int,
            ): Int = onBlock(b, from, to, stream, flags)

            override fun dataStart(
                stream: Int,
                length: Int,
                padded: Boolean,
                pad: Int,
            ): Int = beginData(stream, length, padded, pad)

            override fun dataBytes(
                input: Inlet,
                n: Int,
            ): Int = readData(input, n)

            override fun dataEnd(flags: Int): Int = endData(flags)

            override fun frame(
                b: ReadBuffer,
                type: Int,
                flags: Int,
                stream: Int,
                start: Int,
                end: Int,
            ): Int = onOtherFrame(b, type, stream, start, end - start)

            override fun windowUpdate(
                stream: Int,
                increment: Long,
            ): Int = onWindowUpdate(stream, increment)

            override fun shiftSendWindows(delta: Long): Int = shiftWindows(delta)

            override fun goAwayCut(last: Int): Int = cutAbove(last)

            override fun collectCredit() = this@H2Client.collectCredit()

            override fun writeControl(out: Outlet): Boolean = writeStreamControl(out)

            override fun writeStreams(out: Outlet) = this@H2Client.writeStreams(out)

            override fun active(): Int = active

            override fun endAll(end: End) = this@H2Client.endAll(end)

            // This side opened every stream: it accepted none from the server.
            override fun lastStreamId(): Int = 0
        }

    private val link = H2Link(H2Role.Client, settings, factory, watch, rules)
    private val heads = ClientHeads(link.encoder, scheme)
    private val head = Head(link.decoder)
    private val endCancelled = End.WeReset(H2Code.Cancel)

    private val slots = Array(settings.maxConcurrentStreams) { Slot() }
    private var active = 0
    private var nextId = 1
    private var turn = 0

    // Flows of ended streams whose pieces are still held, and flows free for a stream's next place.
    private val heldFlows = ArrayList<Flow>()
    private val spareFlows = ArrayList<Flow>()

    // The DATA frame being read: the stream its octets go to, [NoSlot] when they are dropped.
    private var dataSlot: Slot = NoSlot

    // ── writing content ──────────────────────────────────────────────────────────────────────────────────────────
    private var out: Outlet = NoOutlet
    private var writing: Slot = NoSlot
    private val contentOutlet =
        object : ContentOutlet {
            override fun piece(piece: ByteSegments): Put = offerPiece(piece)

            override fun finish(trailers: Fields): Put = offerFinish(trailers)
        }

    /**
     * Opens a stream for [request] with [content] ([RequestContent.None] for none), its response to [events].
     * [H2Open.Busy] while every stream the connection may run is running; [H2Open.Closed] once it opens no more.
     *
     * @throws ConnectionSpecificField when [request] has a field HTTP/2 does not carry.
     * @throws ConnectNotSupported for CONNECT.
     * @throws ContentLengthMismatch when [request] declares content and [content] is [RequestContent.None].
     */
    public fun send(
        request: RequestHead,
        content: RequestContent,
        events: ResponseEvents<ReceivedHead>,
    ): H2Open {
        if (request.method == Method.Connect) throw ConnectNotSupported()
        val declared = checkRequest(request.fields)
        if (content === RequestContent.None && declared > 0) throw ContentLengthMismatch(declared, 0)
        return open(request, NoExtended, content, events, declared)
    }

    /**
     * What the server's SETTINGS said of the extended CONNECT method (RFC 8441 §3): [H2ConnectProtocol.Unknown] until its first
     * SETTINGS frame was read, then [H2ConnectProtocol.Enabled] or [H2ConnectProtocol.Disabled]. A client must not use [tunnel]
     * before it is [H2ConnectProtocol.Enabled].
     */
    public fun connectProtocol(): H2ConnectProtocol = link.connectProtocol

    /**
     * Opens a stream that is a byte tunnel: an extended CONNECT request (RFC 8441 §4) with `:protocol`, `:scheme`, `:path` and
     * `:authority` from [connect]. Its head is HEADERS without END_STREAM, its [content] is pulled as DATA as the windows allow
     * and ends with END_STREAM when it finishes (the tunnel's closeWrite), and the answer goes to [events]: a 2xx head opens the
     * tunnel and its DATA is the other direction (END_STREAM is the peer's end); any other head is a refusal the caller reads
     * from [events]. [cancel] and [reset] end both directions with RST_STREAM.
     *
     * [H2TunnelOpen.NotYetKnown] before the server's SETTINGS were read and [H2TunnelOpen.NotEnabled] when it did not enable the
     * method: nothing is sent either way (§3: a client MUST NOT use it then).
     *
     * @throws ConnectionSpecificField when [connect] has a field HTTP/2 does not carry.
     */
    public fun tunnel(
        connect: ExtendedConnect,
        content: RequestContent,
        events: ResponseEvents<ReceivedHead>,
    ): H2TunnelOpen {
        when (link.connectProtocol) {
            H2ConnectProtocol.Unknown -> return H2TunnelOpen.NotYetKnown
            H2ConnectProtocol.Disabled -> return H2TunnelOpen.NotEnabled
            H2ConnectProtocol.Enabled -> Unit
        }
        checkRequest(connect.fields)
        return open(NoRequest.head, connect, content, events, -1L).fold(
            { stream -> H2TunnelOpen.Opened(stream) },
            { H2TunnelOpen.Busy },
            { H2TunnelOpen.Closed },
        )
    }

    private fun open(
        request: RequestHead,
        extended: ExtendedConnect,
        content: RequestContent,
        events: ResponseEvents<ReceivedHead>,
        declared: Long,
    ): H2Open {
        if (link.conn != Conn.Preface && link.conn != Conn.Open) return H2Open.Closed
        if (nextId > MAX_STREAM_ID) return H2Open.Closed
        if (active >= settings.maxConcurrentStreams || active >= link.peerMaxStreams) return H2Open.Busy
        val slot = freeSlot()
        val id = nextId
        nextId += 2
        slot.id = id
        slot.request = request
        slot.extended = extended
        slot.content = content
        slot.events = events
        slot.send = Send.Head
        slot.receive = Receive.Head
        slot.reset = Owed.No
        slot.sendWindow = link.peerInitialWindow
        slot.receiveWindow =
            if (link.ourAcked ==
                Owed.Yes
            ) {
                settings.streamWindow.inWholeBytes
            } else {
                maxOf(settings.streamWindow.toIntClamped(), H2Settings.DEFAULT_WINDOW).toLong()
            }
        slot.consumed = 0
        slot.flow.connection = ConnCredit.OnRelease
        slot.declared = declared
        slot.offered = 0
        slot.hasPending = Owed.No
        slot.noContent = if (request.method == Method.Head) Owed.Yes else Owed.No
        slot.expected = -1
        slot.received = 0
        slot.stalledAt = NOT_STALLED
        active++
        watch.tell(Http2, Level.Info) { link ->
            H2StreamOpened(Where.Stream(link, id.toLong()), targetOf(if (extended === NoExtended) request else extended.asHead()))
        }
        return H2Open.opened(id)
    }

    /**
     * Cancels [stream]: RST_STREAM(CANCEL) goes out, so a request cut half way in its upload is never read as complete, and its events end
     * with `End.WeReset(H2Code.Cancel)`. The connection and the other streams go on. (A body that throws is another end: RST_STREAM(INTERNAL_ERROR).)
     */
    public fun cancel(stream: H2Stream) {
        val slot = find(stream.id)
        if (slot === NoSlot || slot.reset == Owed.Yes) return
        if (slot.send == Send.Head) {
            // Nothing was sent for it: it ends here, and no frame names it.
            slot.send = Send.Done
            endExchange(slot, endCancelled)
            release(slot)
            return
        }
        resetStream(slot, H2Code.Cancel, endCancelled)
    }

    /**
     * Ends [stream] with RST_STREAM([code]) (RFC 9113 §6.4): both directions end, unsent content is dropped, and its events end
     * with `End.WeReset(code)`. A tunnel's reset (RFC 8441 §4: RST_STREAM is the abrupt end of a tunnel). No-op for a stream that
     * is already over. [cancel] is this with [H2Code.Cancel].
     */
    public fun reset(
        stream: H2Stream,
        code: H2Code,
    ) {
        val slot = find(stream.id)
        if (slot === NoSlot || slot.reset == Owed.Yes) return
        if (slot.send == Send.Head) {
            slot.send = Send.Done
            endExchange(slot, End.WeReset(code))
            release(slot)
            return
        }
        resetStream(slot, code, End.WeReset(code))
    }

    /** Closes the connection in order: GOAWAY now, no new streams, the link finished once the streams in flight end. */
    public fun close(by: CloseAsker = CloseAsker.App): Unit = link.close(by)

    /**
     * How the connection ended, given [link], the end its link reported: a failure this side recorded (a violation, a
     * bound passed, a deadline) when there was one; the server's GOAWAY when it sent one ([End.PeerClosed] with its
     * code, the debug data as the reason); else [link] itself.
     */
    public fun verdict(link: Failure): Failure = this.link.verdict(link)

    /**
     * The requests in flight that no response head has answered, in the words of [RequestUnfinished]: [RequestUnfinished.NotSent] while
     * the request's own HEADERS never left, else [RequestUnfinished.SentNoAck] with the content bytes handed to the link. What a stream's
     * end already told its events (a GOAWAY's refused streams, a reset) is not listed again. Read on the lane, when the connection ends.
     */
    public fun unfinished(): List<RequestUnfinished> {
        if (active == 0) return emptyList()
        val found = ArrayList<RequestUnfinished>()
        for (slot in slots) {
            if (slot.id == 0 || slot.receive != Receive.Head) continue
            found.add(
                if (slot.send == Send.Head) {
                    RequestUnfinished.NotSent(slot.id.toLong())
                } else {
                    RequestUnfinished.SentNoAck(slot.id.toLong(), contentOut(slot).bytes)
                },
            )
        }
        return found
    }

    /** The content bytes of [slot]'s request that went into DATA frames: what it offered, less the part of a held piece still held back. */
    private fun contentOut(slot: Slot): Long =
        if (slot.hasPending == Owed.Yes) {
            slot.offered - (byteSegmentsOf(slot.pending).size.inWholeBytes - slot.pendingSent)
        } else {
            slot.offered
        }
    /** Records a PING as owed; [onFlush] sends it, and fails the connection if its ACK takes [H2Settings.pingWait]. */
    override fun probe(now: Nanos): Unit = link.probe()

    // ── the Machine: the link reads and writes; the rules above are asked ─────────────────────────────────────────────

    override fun onBytes(
        input: Inlet,
        mark: Mark,
        now: Nanos,
    ): Want = link.onBytes(input, mark, now)

    override fun onFlush(
        out: Outlet,
        now: Nanos,
    ): Next = link.onFlush(out, now)

    override fun onEnd(
        end: Failure,
        now: Nanos,
    ): Unit = link.onEnd(end, now)

    override fun toString(): String = "H2Client(conn=${link.conn}, active=$active, next=$nextId)"

    // ── frames in ────────────────────────────────────────────────────────────────────────────────────────────────

    private fun fail(why: H2Violation): Int = link.fail(why)

    // The frames the link leaves to the stream rules: RST_STREAM, PRIORITY, PUSH_PROMISE (never sent to a client that disabled it)
    // and the unknown, which §4.1 and §5.5 say to ignore.
    private fun onOtherFrame(
        b: ReadBuffer,
        type: Int,
        stream: Int,
        start: Int,
        length: Int,
    ): Int =
        when (type) {
            RST_STREAM -> {
                if (length != 4) return fail(H2Violation.Frame.FrameSizeForType)
                if (stream == 0) return fail(H2Violation.Frame.WrongStreamZero)
                if (rules.isIdle(stream)) return fail(H2Violation.Frame.IdleStream)
                val slot = find(stream)
                if (slot !== NoSlot) onReset(slot, H2Code.decode(b.getInt(start).toLong() and 0xFFFF_FFFFL))
                STEP_ON
            }
            PRIORITY -> {
                if (stream == 0) return fail(H2Violation.Frame.WrongStreamZero)
                if (length != 5) {
                    val slot = find(stream)
                    if (slot !== NoSlot) streamError(slot, H2Violation.Frame.FrameSizeForType)
                }
                STEP_ON
            }
            PUSH_PROMISE -> fail(H2Violation.Frame.PushDisabled)
            else -> STEP_ON // §4.1, §5.5: unknown frame types are ignored.
        }

    // A whole header block for [stream]: decoded always (the table must follow the encoder), delivered when it is live.
    private fun onBlock(
        b: ReadBuffer,
        from: Int,
        to: Int,
        stream: Int,
        flags: Int,
    ): Int {
        val slot = find(stream)
        val kind = if (slot !== NoSlot && slot.receive == Receive.Body) HpackDecoder.TRAILERS else HpackDecoder.RESPONSE
        val decoded = link.decoder.decode(b, from, to, kind)
        if (decoded == HpackDecoder.OVERRUN) {
            return link.overrun()
        }
        if (decoded != HpackDecoder.OK) return link.fail(Rule.violations[decoded])
        if (slot === NoSlot || slot.receive == Receive.Done) return STEP_ON
        val endStream = flags and END_STREAM != 0
        if (link.decoder.malformed != HpackDecoder.NO_RULE) return streamError(slot, Rule.violations[link.decoder.malformed])
        if (slot.receive == Receive.Body) {
            if (!endStream) return streamError(slot, H2Violation.Message.UnexpectedHeaders)
            if (slot.expected >= 0 && slot.expected != slot.received) return streamError(slot, H2Violation.Message.ContentLength)
            completeResponse(slot, link.decoder.fields)
            return STEP_ON
        }
        val code = link.decoder.status
        if (code == HpackDecoder.INVALID_STATUS) return streamError(slot, H2Violation.Message.MalformedStatus)
        if (code < 200) {
            if (endStream) return streamError(slot, H2Violation.Message.MalformedStatus)
            slot.events.head(head)
            return STEP_ON
        }
        val expected = expectedLength()
        if (expected == BAD_LENGTH) return streamError(slot, H2Violation.Message.ContentLength)
        if (code == 204 || code == 304) slot.noContent = Owed.Yes
        slot.expected = if (slot.noContent == Owed.Yes) 0 else expected
        watch.tell(Http2, Level.Info) { link -> H2StreamAnswered(Where.Stream(link, slot.id.toLong()), code) }
        slot.events.head(head)
        if (slot.reset == Owed.Yes || slot.receive == Receive.Done) return STEP_ON
        if (endStream) {
            if (slot.expected > 0) return streamError(slot, H2Violation.Message.ContentLength)
            completeResponse(slot, Fields.Empty)
        } else {
            slot.receive = Receive.Body
        }
        return STEP_ON
    }

    // The Content-Length of the head just decoded: -1 when absent, BAD_LENGTH when invalid or contradictory.
    private fun expectedLength(): Long {
        val f = link.decoder.fields
        var length = -1L
        for (i in 0 until f.size) {
            if (f.id(i) != CONTENT_LENGTH) continue
            val one = ContentLength.read(f.arena, f.valueStart(i), f.valueEnd(i)).fold({ it }, { BAD_LENGTH })
            if (one == BAD_LENGTH || (length >= 0 && one != length)) return BAD_LENGTH
            length = one
        }
        return length
    }

    private fun beginData(
        stream: Int,
        length: Int,
        padded: Boolean,
        pad: Int,
    ): Int {
        val slot = find(stream)
        var target: Slot = NoSlot
        val closed = closedKind(stream, slot)
        if (slot !== NoSlot && slot.receive != Receive.Done && slot.reset == Owed.No) {
            when {
                slot.receive == Receive.Head -> {
                    link.connConsumed += length
                    streamError(slot, H2Violation.Message.UnexpectedData)
                }
                length > slot.receiveWindow -> {
                    link.connConsumed += length
                    streamError(slot, H2Violation.Flow.WindowExceeded)
                }
                else -> {
                    slot.receiveWindow -= length
                    target = slot
                }
            }
        } else {
            // A closed stream's DATA still spends the connection's window: credit it back as it is read (§6.9). That holds for a
            // stream this side reset too (§5.1: frames in flight when it did are ignored), which is why only the streams the
            // peer ended are answered below.
            link.connConsumed += length
            if (closed != CLOSED_NOT) {
                val step = closedFrame(stream, slot, closed)
                if (step != STEP_ON) return step
            }
        }
        if (target !== NoSlot && padded) {
            // The pad-length octet and the padding are never handed up: credit them now.
            link.connConsumed += 1 + pad
            target.consumed += 1 + pad
        }
        dataSlot = target
        return STEP_ON
    }

    // [n] octets of the frame's content: handed up as a kept piece, or dropped (credited already: when the frame began, or when its
    // stream was reset).
    private fun readData(
        input: Inlet,
        n: Int,
    ): Int {
        val b = input.bytes
        val slot = dataSlot
        if (slot !== NoSlot && slot.receive == Receive.Body && slot.reset == Owed.No) {
            slot.received += n
            if (slot.expected >= 0 && slot.received > slot.expected) {
                b.position(b.position() + n)
                link.connConsumed += n
                link.dataLeft -= n
                streamError(slot, H2Violation.Message.ContentLength)
                return H2Link.DATA_STOPPED
            }
            slot.flow.held += n
            slot.events.piece(input.keep(n, slot.flow.credit))
        } else {
            b.position(b.position() + n)
        }
        return H2Link.DATA_TAKEN
    }

    private fun endData(flags: Int): Int {
        val slot = dataSlot
        dataSlot = NoSlot
        if (flags and END_STREAM != 0 && slot !== NoSlot && slot.receive == Receive.Body && slot.reset == Owed.No) {
            if (slot.expected >= 0 && slot.expected != slot.received) {
                streamError(slot, H2Violation.Message.ContentLength)
                return STEP_ON
            }
            completeResponse(slot, Fields.Empty)
        }
        return STEP_ON
    }

    // §6.9.2: a change of the peer's INITIAL_WINDOW_SIZE moves every open stream's send window by the difference.
    private fun shiftWindows(delta: Long): Int {
        for (slot in slots) {
            if (slot.id == 0) continue
            slot.sendWindow += delta
            if (slot.sendWindow > MAX_WINDOW) return STEP_FAILED
        }
        return STEP_ON
    }

    // §6.8: streams above the last id were not processed; any method may be sent again.
    private fun cutAbove(last: Int): Int {
        val refused = End.PeerReset(H2Code.RefusedStream)
        var cut = 0
        for (slot in slots) {
            if (slot.id > last) {
                if (slot.receive != Receive.Done) endExchange(slot, refused)
                release(slot)
                cut++
            }
        }
        return cut
    }

    private fun onWindowUpdate(
        stream: Int,
        increment: Long,
    ): Int {
        val slot = find(stream)
        if (slot === NoSlot || slot.reset == Owed.Yes) return STEP_ON
        if (increment == 0L) return streamError(slot, H2Violation.Flow.ZeroWindowIncrement)
        slot.sendWindow += increment
        if (slot.sendWindow > MAX_WINDOW) return streamError(slot, H2Violation.Flow.WindowOverflow)
        return STEP_ON
    }

    // The control frames the streams owe: their RST_STREAMs, and the credit of a stream read from. False when [out] has no room.
    private fun writeStreamControl(out: Outlet): Boolean {
        for (slot in slots) {
            if (slot.id == 0) continue
            if (slot.reset == Owed.Yes) {
                if (!writeReset(out, slot)) return false
                continue
            }
            if (slot.receive == Receive.Body && slot.consumed >= settings.streamWindow.inWholeBytes / 2) {
                val w = out.buffer()
                if (w.remaining() < FRAME_HEADER + 4) return false
                frameHeader(w, 4, WINDOW_UPDATE, 0, slot.id)
                w.writeInt(slot.consumed.toInt())
                slot.receiveWindow += slot.consumed
                slot.consumed = 0
            }
        }
        return true
    }

    private fun onReset(
        slot: Slot,
        code: H2Code,
    ) {
        watch.tell(Http2, Level.Warning) { link -> H2StreamReset(Where.Stream(link, slot.id.toLong()), H2Side.Peer, code) }
        if (slot.receive != Receive.Done) endExchange(slot, End.PeerReset(code))
        link.notePeerClosed(slot.id, reset = true)
        // A reset after a whole response (NO_ERROR: §8.1) only stops the request's content.
        slot.send = Send.Done
        slot.receive = Receive.Done
        slot.reset = Owed.No
        release(slot)
    }

    private fun writeStreams(out: Outlet) {
        this.out = out
        // Heads go out in stream order: a higher id first would close every lower idle one (§5.1.1).
        while (true) {
            var next: Slot = NoSlot
            for (slot in slots) {
                if (slot.id != 0 && slot.send == Send.Head && slot.reset == Owed.No && (next === NoSlot || slot.id < next.id)) next = slot
            }
            if (next === NoSlot || !writeRequestHead(out, next)) break
        }
        val n = slots.size
        val first = turn
        turn = (turn + 1) % n
        for (k in 0 until n) {
            val slot = slots[(first + k) % n]
            if (slot.id == 0 || slot.reset == Owed.Yes) continue
            if (slot.send == Send.Content) {
                writing = slot
                if (slot.hasPending == Owed.No || drainPending(slot)) writeContent(slot)
                writing = NoSlot
            }
            if (watch !== HttpWatch.Off) noteStall(slot)
            if (slot.send == Send.Done && slot.receive == Receive.Done) release(slot)
        }
        this.out = NoOutlet
    }

    // Tells when [slot] begins to wait for a window to open, and when it may send again: told only for a watched connection.
    private fun noteStall(slot: Slot) {
        val blocked = slot.send == Send.Content && allowed(slot) == 0
        val which = if (link.connSend <= 0) H2Window.Connection else H2Window.Stream
        if (blocked && slot.stalledAt == NOT_STALLED) {
            slot.stalledAt = link.nowRaw
            slot.stalledOn = which
            watch.tell(Http2, Level.Warning) { link -> H2WindowStalled(Where.Stream(link, slot.id.toLong()), which) }
        } else if (!blocked && slot.stalledAt != NOT_STALLED) {
            val took = (link.nowRaw - slot.stalledAt).nanoseconds
            val on = slot.stalledOn
            slot.stalledAt = NOT_STALLED
            watch.tell(Http2, Level.Info) { link -> H2WindowOpened(Where.Stream(link, slot.id.toLong()), on, took) }
        }
    }

    // The RST_STREAM [slot] owes, and the slot with it; false when [out] has no room yet.
    private fun writeReset(
        out: Outlet,
        slot: Slot,
    ): Boolean {
        val w = out.buffer()
        if (w.remaining() < FRAME_HEADER + 4) return false
        frameHeader(w, 4, RST_STREAM, 0, slot.id)
        w.writeInt(slot.resetCode.wire.toInt())
        slot.reset = Owed.No
        release(slot)
        return true
    }

    // A source that throws (or a piece past the request's Content-Length) ends its own stream: RST_STREAM(INTERNAL_ERROR) goes out,
    // so the server never reads the cut content as complete, and the stream's events end with the throw. Nothing else ends.
    private fun writeContent(slot: Slot) {
        try {
            slot.content.writeTo(contentOutlet)
        } catch (e: Exception) {
            resetStream(slot, H2Code.InternalError, End.Threw(e))
            writeReset(out, slot) // else the next flush sends it
        }
    }

    private fun writeRequestHead(
        out: Outlet,
        slot: Slot,
    ): Boolean {
        val request = slot.request
        val extended = slot.extended
        val endStream = slot.content === RequestContent.None
        if (!fitsBlock(out, if (extended === NoExtended) requestBound(request) else extendedBound(extended))) return false
        link.encoder.begin()
        if (extended === NoExtended) heads.encodeRequest(request) else heads.encodeExtended(extended)
        link.encoder.end()
        writeBlock(out, slot.id, if (endStream) END_STREAM else 0)
        slot.send = if (endStream) Send.Done else Send.Content
        return true
    }

    private fun drainPending(slot: Slot): Boolean {
        val piece = byteSegmentsOf(slot.pending)
        val n = piece.size.inWholeBytes.toInt()
        while (slot.pendingSent < n) {
            val allowed = allowed(slot)
            if (allowed == 0) return false
            val left = n - slot.pendingSent
            if (slot.pendingSent == 0 && left <= allowed) {
                // Whole, by reference: the link owns the piece from here.
                if (!linkData(slot, piece, 0)) return false
                slot.hasPending = Owed.No
                return true
            }
            val w = out.buffer()
            val take = minOf(allowed, left, w.remaining() - FRAME_HEADER)
            if (take <= 0) return false
            frameHeader(w, take, DATA, 0, slot.id)
            copyRange(piece, slot.pendingSent, take, w)
            slot.pendingSent += take
            spend(slot, take)
        }
        dropPending(slot)
        return true
    }

    // The piece the windows held back goes: closed, as every owned piece is once the stream is done with it.
    private fun dropPending(slot: Slot) {
        if (slot.hasPending == Owed.Yes) byteSegmentsOf(slot.pending).close()
        slot.hasPending = Owed.No
        slot.pending = 0L
        slot.pendingSent = 0
    }

    private fun offerPiece(piece: ByteSegments): Put {
        val slot = writing
        if (slot === NoSlot) throw NoExchangeOutlet()
        if (slot.hasPending == Owed.Yes || slot.send != Send.Content) return Put.Full
        val n = piece.size.inWholeBytes.toInt()
        if (slot.declared >= 0 && slot.offered + n > slot.declared) throw ContentLengthMismatch(slot.declared, slot.offered + n)
        if (n == 0) {
            piece.close()
            return Put.Taken
        }
        val allowed = allowed(slot)
        if (allowed == 0) return Put.Full
        if (n <= allowed) {
            if (!linkData(slot, piece, 0)) return Put.Full
            slot.offered += n
            return Put.Taken
        }
        // Larger than the windows allow now: it is the stream's, sent as credit and room come.
        slot.offered += n
        slot.pending = handleOf(piece)
        slot.pendingSent = 0
        slot.hasPending = Owed.Yes
        drainPending(slot).discard()
        return Put.Taken
    }

    private fun offerFinish(trailers: Fields): Put {
        val slot = writing
        if (slot === NoSlot) throw NoExchangeOutlet()
        if (slot.hasPending == Owed.Yes || slot.send != Send.Content) return Put.Full
        if (slot.declared >= 0 && slot.offered != slot.declared) throw ContentLengthMismatch(slot.declared, slot.offered)
        if (trailers.size == 0) {
            val w = out.buffer()
            if (w.remaining() < FRAME_HEADER) return Put.Full
            frameHeader(w, 0, DATA, END_STREAM, slot.id)
        } else {
            checkTrailers(trailers)
            if (!fitsBlock(out, fieldsBound(trailers))) return Put.Full
            link.encoder.begin()
            for (i in 0 until trailers.size) link.encoder.field(trailers, i)
            link.encoder.end()
            writeBlock(out, slot.id, END_STREAM)
        }
        slot.send = Send.Done
        return Put.Taken
    }

    // What the stream may send now: both windows and the server's frame size.
    private fun allowed(slot: Slot): Int {
        val window = minOf(slot.sendWindow, link.connSend)
        if (window <= 0) return 0
        return minOf(window, link.peerMaxFrame.toLong()).toInt()
    }

    // DATA framing [piece] whole, linked by reference after its header (the link takes it over); false (nothing written,
    // [piece] still the caller's) without room.
    private fun linkData(
        slot: Slot,
        piece: ByteSegments,
        flags: Int,
    ): Boolean {
        val w = out.buffer()
        if (w.remaining() < FRAME_HEADER) return false
        val n = piece.size.inWholeBytes.toInt()
        val mark = w.position()
        frameHeader(w, n, DATA, flags, slot.id)
        if (out.link(piece, Mark.None) == Put.Full) {
            w.position(mark)
            return false
        }
        spend(slot, n)
        return true
    }

    private fun spend(
        slot: Slot,
        n: Int,
    ) {
        slot.sendWindow -= n
        link.connSend -= n
    }

    // Whether a block of at most [bound] octets fits now, as HEADERS and CONTINUATION frames.
    private fun fitsBlock(
        out: Outlet,
        bound: Int,
    ): Boolean = out.buffer().remaining() >= bound + FRAME_HEADER * (bound / link.peerMaxFrame + 1)

    private fun writeBlock(
        out: Outlet,
        stream: Int,
        endStream: Int,
    ) {
        val block = link.encoder.block
        val total = block.remaining()
        val w = out.buffer()
        var at = 0
        var type = HEADERS
        while (true) {
            val n = minOf(total - at, link.peerMaxFrame)
            val last = at + n == total
            val flags = (if (last) END_HEADERS else 0) or (if (type == HEADERS) endStream else 0)
            frameHeader(w, n, type, flags, stream)
            w.write(block, at, n)
            at += n
            if (last) return
            type = CONTINUATION
        }
    }

    // ── streams ──────────────────────────────────────────────────────────────────────────────────────────────────

    private fun completeResponse(
        slot: Slot,
        trailers: Fields,
    ) {
        slot.receive = Receive.Done
        link.notePeerClosed(slot.id, reset = false)
        // The response is whole: what the caller still holds of it is credited to the connection as it is released.
        tellEnd(slot, End.PeerFinished, trailers)
        if (slot.send == Send.Done) release(slot)
    }

    private fun streamError(
        slot: Slot,
        why: H2Violation,
    ): Int {
        resetStream(slot, why.code, why)
        return STEP_ON
    }

    private fun resetStream(
        slot: Slot,
        code: H2Code,
        end: End,
    ) {
        watch.tell(Http2, Level.Warning) { link -> H2StreamReset(Where.Stream(link, slot.id.toLong()), H2Side.Us, code) }
        if (slot.receive != Receive.Done) endExchange(slot, end)
        slot.send = Send.Done
        slot.receive = Receive.Done
        slot.reset = Owed.Yes
        slot.resetCode = code
        if (dataSlot === slot) {
            // The rest of the frame in progress is read and dropped: its window goes back to the connection now.
            link.connConsumed += link.dataLeft
            dataSlot = NoSlot
        }
    }

    // The response did not complete: what the caller still holds of it is the connection's again now (Netty's rule on
    // a stream's close), so a reset stream's pieces never hold the connection's window; their releases credit nothing.
    private fun endExchange(
        slot: Slot,
        end: End,
    ) {
        link.connConsumed += slot.flow.returnAll()
        tellEnd(slot, end, Fields.Empty)
    }

    private fun tellEnd(
        slot: Slot,
        end: End,
        trailers: Fields,
    ) {
        val to = slot.events
        slot.receive = Receive.Done
        slot.events = NoEvents
        watch.tell(Http2, Level.Warning) { link -> H2StreamEnded(Where.Stream(link, slot.id.toLong()), end, slot.received.bytes) }
        to.ended(end, trailers)
    }

    // Takes the octets callers released since the last flush: to the stream still reading them and to the connection.
    private fun collectCredit() {
        for (slot in slots) {
            if (slot.id == 0) continue
            val flow = slot.flow
            val released = flow.credit.take().inWholeBytes
            if (released == 0L) continue
            flow.held -= released
            if (flow.connection == ConnCredit.OnRelease) link.connConsumed += released
            if (slot.receive == Receive.Body && slot.reset == Owed.No) slot.consumed += released
        }
        var i = 0
        while (i < heldFlows.size) {
            val flow = heldFlows[i]
            val released = flow.credit.take().inWholeBytes
            flow.held -= released
            if (flow.connection == ConnCredit.OnRelease) link.connConsumed += released
            if (flow.held == 0L) {
                heldFlows[i] = heldFlows[heldFlows.size - 1]
                heldFlows.removeAt(heldFlows.size - 1)
                spareFlows.add(flow)
            } else {
                i++
            }
        }
    }

    private fun endAll(end: End) {
        for (slot in slots) {
            if (slot.id == 0) continue
            if (slot.receive != Receive.Done) endExchange(slot, end)
            slot.send = Send.Done
            slot.reset = Owed.No
            release(slot)
        }
    }

    private fun release(slot: Slot) {
        if (slot.id == 0) return
        if (slot.flow.held != 0L) {
            // Pieces of this stream are still out: their flow waits for them, and the place takes a free one.
            heldFlows.add(slot.flow)
            slot.flow = if (spareFlows.isEmpty()) Flow() else spareFlows.removeAt(spareFlows.size - 1)
        }
        slot.id = 0
        slot.content = RequestContent.None
        slot.events = NoEvents
        slot.request = NoRequest.head
        slot.extended = NoExtended
        dropPending(slot)
        active--
    }

    private fun freeSlot(): Slot {
        for (slot in slots) if (slot.id == 0) return slot
        // send checks active against the slots before it asks: a slot is always free here.
        throw NoFreeSlot()
    }

    private fun find(id: Int): Slot {
        for (slot in slots) if (slot.id == id) return slot
        return NoSlot
    }

    // A stream this side has not opened: an id at or above the next one (server-opened ids are even: never valid).
    private fun isIdle(stream: Int): Boolean = stream >= nextId || stream and 1 == 0

    // §5.1, closed: a live stream whose response ended is closed to the peer's frames; one with no state is asked of the link's ring.
    private fun closedKind(
        stream: Int,
        slot: Slot,
    ): Int {
        if (slot !== NoSlot) return if (slot.receive == Receive.Done && slot.reset == Owed.No) CLOSED_STREAM else CLOSED_NOT
        return link.ringKind(stream)
    }

    private fun closedFrame(
        stream: Int,
        slot: Slot,
        kind: Int,
    ): Int {
        if (kind == CLOSED_CONNECTION) return fail(H2Violation.Frame.StreamClosed)
        if (slot !== NoSlot) return streamError(slot, H2Violation.Frame.StreamClosed)
        return link.oweClosed(stream)
    }

    private companion object {
        const val BAD_LENGTH = -2L
        val CONTENT_LENGTH = FieldNames.idOf(FieldNames.ContentLength)

        fun Put.discard() = Unit

        fun Boolean.discard() = Unit
    }

    // The final response head as the decoder last read it.
    private class Head(
        private val decoder: HpackDecoder,
    ) : ReceivedHead {
        override val status: Status get() = Status(decoder.status)
        override val version: HttpVersion get() = HttpVersion.Http2
        override val fields: NamedFields get() = decoder.fields

        override fun toHead(factory: BufferFactory): ResponseHead {
            val list = FieldList(factory)
            val f = decoder.fields
            for (i in 0 until f.size) list.addBinary(f.name(i), f.value(i))
            return ResponseHead(status, version, list)
        }

        override fun toString(): String = "ReceivedHead(HTTP/2 ${decoder.status}, fields=${decoder.fields.size})"
    }
}

/** A [ContentOutlet] was used outside the [RequestContent.writeTo] call that lent it. */
@ExperimentalHttpApi
public class NoExchangeOutlet : IllegalStateException() {
    override fun toString(): String = "NoExchangeOutlet"
}
