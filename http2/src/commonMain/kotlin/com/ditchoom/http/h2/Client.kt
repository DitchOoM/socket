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
    internal val settings: H2Settings,
    /** `:scheme` for an origin-form target: [Scheme.Https] over TLS, [Scheme.Http] over cleartext. */
    internal val scheme: Scheme,
    /** Where the connection's own buffers come from: its HPACK tables and arena, its header block, a GOAWAY's text. */
    internal val factory: BufferFactory,
    /**
     * Whether this connection tells facts ([Http2]), and as which link. The client never reads a transport's config: whoever
     * builds it passes `HttpWatch.of(transport.watch(), <a link name of its own per connection>)`, as the HTTP/1.1 pool does for
     * each connection it opens. Nothing in the library builds an [H2Client] for an application yet, so until something does,
     * only the builder of a client (a test, a replay's [Http2Protocol]) can switch the facts on; the default tells nothing.
     */
    internal val watch: HttpWatch = HttpWatch.Off,
) : Machine,
    Probe {

    // The connection's rules (framing, SETTINGS, PING, GOAWAY, the connection window, HPACK) are the link's; this table is the
    // client's stream rules, which the link asks as it reads and writes.
    internal val rules =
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

    internal val link = H2Link(H2Role.Client, settings, factory, watch, rules)
    internal val heads = ClientHeads(link.encoder, scheme)
    internal val head = Head(link.decoder)
    internal val endCancelled = End.WeReset(H2Code.Cancel)

    internal val slots = Array(settings.maxConcurrentStreams) { Slot() }
    internal var active = 0
    internal var nextId = 1
    internal var turn = 0

    // Flows of ended streams whose pieces are still held, and flows free for a stream's next place.
    internal val heldFlows = ArrayList<Flow>()
    internal val spareFlows = ArrayList<Flow>()

    // The DATA frame being read: the stream its octets go to, [NoSlot] when they are dropped.
    internal var dataSlot: Slot = NoSlot

    // ── writing content ──────────────────────────────────────────────────────────────────────────────────────────
    internal var out: Outlet = NoOutlet
    internal var writing: Slot = NoSlot
    internal val contentOutlet =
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

    internal fun open(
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
    internal fun contentOut(slot: Slot): Long =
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

    internal fun fail(why: H2Violation): Int = link.fail(why)

    // The frames the link leaves to the stream rules: RST_STREAM, PRIORITY, PUSH_PROMISE (never sent to a client that disabled it)
    // and the unknown, which §4.1 and §5.5 say to ignore.
    internal fun onOtherFrame(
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

    // §6.9.2: a change of the peer's INITIAL_WINDOW_SIZE moves every open stream's send window by the difference.
    internal fun shiftWindows(delta: Long): Int {
        for (slot in slots) {
            if (slot.id == 0) continue
            slot.sendWindow += delta
            if (slot.sendWindow > MAX_WINDOW) return STEP_FAILED
        }
        return STEP_ON
    }

    // §6.8: streams above the last id were not processed; any method may be sent again.
    internal fun cutAbove(last: Int): Int {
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

    internal fun onWindowUpdate(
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
    internal fun writeStreamControl(out: Outlet): Boolean {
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

    internal fun onReset(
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

    // ── streams ──────────────────────────────────────────────────────────────────────────────────────────────────

    internal fun completeResponse(
        slot: Slot,
        trailers: Fields,
    ) {
        slot.receive = Receive.Done
        link.notePeerClosed(slot.id, reset = false)
        // The response is whole: what the caller still holds of it is credited to the connection as it is released.
        tellEnd(slot, End.PeerFinished, trailers)
        if (slot.send == Send.Done) release(slot)
    }

    internal fun streamError(
        slot: Slot,
        why: H2Violation,
    ): Int {
        resetStream(slot, why.code, why)
        return STEP_ON
    }

    internal fun resetStream(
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
    internal fun endExchange(
        slot: Slot,
        end: End,
    ) {
        link.connConsumed += slot.flow.returnAll()
        tellEnd(slot, end, Fields.Empty)
    }

    internal fun tellEnd(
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
    internal fun collectCredit() {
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

    internal fun endAll(end: End) {
        for (slot in slots) {
            if (slot.id == 0) continue
            if (slot.receive != Receive.Done) endExchange(slot, end)
            slot.send = Send.Done
            slot.reset = Owed.No
            release(slot)
        }
    }

    internal fun release(slot: Slot) {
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

    internal fun freeSlot(): Slot {
        for (slot in slots) if (slot.id == 0) return slot
        // send checks active against the slots before it asks: a slot is always free here.
        throw NoFreeSlot()
    }

    internal fun find(id: Int): Slot {
        for (slot in slots) if (slot.id == id) return slot
        return NoSlot
    }

    // A stream this side has not opened: an id at or above the next one (server-opened ids are even: never valid).
    internal fun isIdle(stream: Int): Boolean = stream >= nextId || stream and 1 == 0

    // §5.1, closed: a live stream whose response ended is closed to the peer's frames; one with no state is asked of the link's ring.
    internal fun closedKind(
        stream: Int,
        slot: Slot,
    ): Int {
        if (slot !== NoSlot) return if (slot.receive == Receive.Done && slot.reset == Owed.No) CLOSED_STREAM else CLOSED_NOT
        return link.ringKind(stream)
    }

    internal fun closedFrame(
        stream: Int,
        slot: Slot,
        kind: Int,
    ): Int {
        if (kind == CLOSED_CONNECTION) return fail(H2Violation.Frame.StreamClosed)
        if (slot !== NoSlot) return streamError(slot, H2Violation.Frame.StreamClosed)
        return link.oweClosed(stream)
    }

    // The final response head as the decoder last read it.
    internal class Head(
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
