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
    private val decoder = HpackDecoder(settings.headerTableSize.toIntClamped(), settings.headLimits, factory)
    private val encoder = HpackEncoder(ENCODER_TABLE, factory)
    private val head = Head(decoder)
    private val endCancelled = End.WeReset(H2Code.Cancel)
    private val endLost = End.Lost(LossKind.Other)

    private val slots = Array(settings.maxConcurrentStreams) { Slot() }
    private var active = 0
    private var nextId = 1
    private var turn = 0

    // ── the connection ───────────────────────────────────────────────────────────────────────────────────────────
    private var conn = Conn.Preface
    private var prefaceSent = Owed.No
    private var failure: End = End.WeFinished
    private var failCode: H2Code = H2Code.NoError
    private var goAway: End = End.WeFinished
    private var goAwayLast = Int.MAX_VALUE
    private var goAwayOwed = Owed.No
    private var closeAt = 0L
    private var peerFinished = Owed.No
    private var closedInOrder = Owed.No

    // Settings: the server's arrived, ours acknowledged; until both, a deadline runs.
    private var peerSettings = Owed.No
    private var ourAcked = Owed.No

    // RFC 8441 §3: the server's SETTINGS_ENABLE_CONNECT_PROTOCOL, unknown until its first SETTINGS frame has been read.
    private var connectProtocol: H2ConnectProtocol = H2ConnectProtocol.Unknown
    private var settingsAt = 0L
    private var acksOwed = 0
    private var peerMaxStreams = Int.MAX_VALUE.toLong()
    private var peerInitialWindow = H2Settings.DEFAULT_WINDOW.toLong()
    private var peerMaxFrame = H2Settings.MIN_FRAME

    // Flow control: what the server may still send us, what we may still send it.
    private var connReceive = settings.connectionWindow.inWholeBytes
    private var connConsumed = 0L
    private var connSend = H2Settings.DEFAULT_WINDOW.toLong()

    // Flows of ended streams whose pieces are still held, and flows free for a stream's next place.
    private val heldFlows = ArrayList<Flow>()
    private val spareFlows = ArrayList<Flow>()

    // PING: answers owed (a ring of payloads) and our own probe.
    private val pongs = LongArray(PONGS)
    private var pongFirst = 0
    private var pongCount = 0
    private var ping = PingState.None
    private var probePayload = 0L
    private var probeAt = 0L

    // The time of the turn being run, on the session's clock: stalls and pings tell how long they lasted from it. Turn code only.
    private var nowRaw = 0L
    private var pingSentAt = 0L

    // ── reading ──────────────────────────────────────────────────────────────────────────────────────────────────
    private var inData = 0
    private var dataLeft = 0
    private var padLeft = 0
    private var dataFlags = 0
    private var dataSlot: Slot = NoSlot
    private var block: PlatformBuffer =
        factory.allocate(
            (
                minOf(settings.maxFrameSize.toIntClamped(), settings.headLimits.maxHeadBytes.toIntClamped()) +
                    64
            ).bytes,
        )
    private var blockStream = 0
    private var blockFlags = 0
    private var inBlock = 0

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
    public fun connectProtocol(): H2ConnectProtocol = connectProtocol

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
        when (connectProtocol) {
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
        if (conn != Conn.Preface && conn != Conn.Open) return H2Open.Closed
        if (nextId > MAX_STREAM_ID) return H2Open.Closed
        if (active >= settings.maxConcurrentStreams || active >= peerMaxStreams) return H2Open.Busy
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
        slot.sendWindow = peerInitialWindow
        slot.receiveWindow =
            if (ourAcked ==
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
    public fun close(by: CloseAsker = CloseAsker.App) {
        if (conn != Conn.Open && conn != Conn.Preface) return
        val inFlight = active
        watch.tell(Http2, Level.Info) { link ->
            H2CloseAsked(link, by, if (inFlight == 0) CloseWaits.Nothing else CloseWaits.StreamsInFlight, inFlight)
        }
        conn = Conn.Closing
        goAwayOwed = Owed.Yes
        failCode = H2Code.NoError
    }

    /**
     * How the connection ended, given [link], the end its link reported: a failure this side recorded (a violation, a
     * bound passed, a deadline) when there was one; the server's GOAWAY when it sent one ([End.PeerClosed] with its
     * code, the debug data as the reason); else [link] itself.
     */
    public fun verdict(link: Failure): Failure =
        when {
            conn == Conn.Failed || conn == Conn.EndedFailed -> failure
            goAwayLast != Int.MAX_VALUE -> goAway
            closedInOrder == Owed.Yes -> End.WeFinished
            else -> link
        }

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
    override fun probe(now: Nanos) {
        if (ping == PingState.None) ping = PingState.Owed
    }

    // ── inbound ──────────────────────────────────────────────────────────────────────────────────────────────────

    override fun onBytes(
        input: Inlet,
        mark: Mark,
        now: Nanos,
    ): Want {
        nowRaw = now.raw
        if (conn == Conn.Failing || conn == Conn.Failed || conn == Conn.EndedFailed || conn == Conn.Ended) return stopped()
        val b = input.bytes
        while (true) {
            if (inData != 0) {
                val step = readData(input, b)
                if (step == STEP_MORE) break
                if (step == STEP_FAILED) return stopped()
                continue
            }
            if (b.remaining() < FRAME_HEADER) {
                if (mark == Mark.Finished) return peerFinishedAt(b.remaining().toLong(), FRAME_HEADER.toLong())
                return if (b.remaining() == 0) Want.More else Want.atLeast(FRAME_HEADER.bytes)
            }
            val at = b.position()
            val length = ((b[at].toInt() and 0xFF) shl 16) or ((b[at + 1].toInt() and 0xFF) shl 8) or (b[at + 2].toInt() and 0xFF)
            val type = b[at + 3].toInt() and 0xFF
            val flags = b[at + 4].toInt() and 0xFF
            val stream = b.getInt(at + 5) and 0x7FFF_FFFF
            if (length > settings.maxFrameSize.toIntClamped()) return failNow(H2Violation.Frame.FrameTooLarge)
            if (peerSettings == Owed.No && type != SETTINGS) return failNow(H2Violation.Settings.PrefaceNotSettings)
            if (inBlock != 0 && (type != CONTINUATION || stream != blockStream)) {
                return failNow(H2Violation.Frame.ExpectedContinuation)
            }
            if (type == DATA) {
                val step = beginData(b, at, length, flags, stream)
                if (step == STEP_MORE) {
                    if (mark == Mark.Finished) return peerFinishedAt(b.remaining().toLong(), FRAME_HEADER + length.toLong())
                    return Want.atLeast((FRAME_HEADER + 1).bytes)
                }
                if (step == STEP_FAILED) return stopped()
                continue
            }
            if (b.remaining() < FRAME_HEADER + length) {
                if (mark == Mark.Finished) return peerFinishedAt(b.remaining().toLong(), FRAME_HEADER + length.toLong())
                return Want.atLeast((FRAME_HEADER + length).bytes)
            }
            if (type == PING && flags and ACK == 0 && pongCount == PONGS) return Want.Hold
            val start = at + FRAME_HEADER
            val end = start + length
            val step = onFrame(b, type, flags, stream, start, end)
            b.position(end)
            if (step == STEP_FAILED) return stopped()
        }
        if (mark == Mark.Finished) return peerFinishedAt(0, 0)
        return Want.More
    }

    override fun onFlush(
        out: Outlet,
        now: Nanos,
    ): Next {
        nowRaw = now.raw
        when (conn) {
            Conn.Ended, Conn.EndedFailed -> return Next.Idle
            // Finished in order; a link that cannot half-close (or a peer that keeps it) is let go after closeWait.
            Conn.Closed -> return if (now.raw >= closeAt) Next.abort(H2Code.NoError) else Next.wakeAt(Nanos(closeAt))
            Conn.Failing -> return failFlush(out, now)
            Conn.Failed -> return if (now.raw >= closeAt) Next.abort(failCode) else Next.wakeAt(Nanos(closeAt))
            else -> Unit
        }
        if (prefaceSent == Owed.No) {
            if (!writePreface(out)) return Next.Idle
            prefaceSent = Owed.Yes
            if (conn == Conn.Preface) conn = Conn.Open
            settingsAt = now.after(settings.settingsWait).raw
        }
        if (!writeControl(out, now)) return deadlines(now)
        if (conn == Conn.Failing) return failFlush(out, now)
        writeStreams(out)
        if (goAwayOwed == Owed.Yes && conn == Conn.Closing) {
            if (!writeGoAway(out, failCode)) return deadlines(now)
            goAwayOwed = Owed.No
        }
        if ((conn == Conn.Closing || conn == Conn.Draining || peerFinished == Owed.Yes) && active == 0 && goAwayOwed == Owed.No) {
            out.cut(Mark.Finished)
            conn = Conn.Closed
            closedInOrder = Owed.Yes
            closeAt = now.after(settings.closeWait).raw
            return Next.wakeAt(Nanos(closeAt))
        }
        return deadlines(now)
    }

    override fun onEnd(
        end: Failure,
        now: Nanos,
    ) {
        val failed = conn == Conn.Failed || conn == Conn.Failing || conn == Conn.EndedFailed
        conn = if (failed) Conn.EndedFailed else Conn.Ended
        val streamEnd: End =
            when {
                failed -> failure
                end == End.PeerFinished -> endLost
                else -> end.asEnd()
            }
        endAll(streamEnd)
    }

    override fun toString(): String = "H2Client(conn=$conn, active=$active, next=$nextId)"

    // ── frames in ────────────────────────────────────────────────────────────────────────────────────────────────

    private fun onFrame(
        b: ReadBuffer,
        type: Int,
        flags: Int,
        stream: Int,
        start: Int,
        end: Int,
    ): Int {
        val length = end - start
        return when (type) {
            HEADERS -> onHeaders(b, flags, stream, start, end)
            CONTINUATION -> onContinuation(b, flags, stream, start, end)
            SETTINGS -> onSettings(b, flags, stream, start, length)
            PING -> {
                if (length != 8) return fail(H2Violation.Frame.FrameSizeForType)
                if (stream != 0) return fail(H2Violation.Frame.WrongStreamZero)
                val payload = b.getLong(start)
                if (flags and ACK != 0) {
                    if (ping == PingState.Sent && payload == probePayload) {
                        ping = PingState.None
                        val took = (nowRaw - pingSentAt).nanoseconds
                        watch.tell(Http2, Level.Info) { link -> H2PingAcked(link, took) }
                    }
                } else {
                    watch.tell(Http2, Level.Debug) { link -> H2PingReceived(link) }
                    pongs[(pongFirst + pongCount) % PONGS] = payload
                    pongCount++
                }
                STEP_ON
            }
            GOAWAY -> onGoAway(b, stream, start, length)
            RST_STREAM -> {
                if (length != 4) return fail(H2Violation.Frame.FrameSizeForType)
                if (stream == 0) return fail(H2Violation.Frame.WrongStreamZero)
                if (isIdle(stream)) return fail(H2Violation.Frame.IdleStream)
                val slot = find(stream)
                if (slot !== NoSlot) onReset(slot, H2Code.decode(b.getInt(start).toLong() and 0xFFFF_FFFFL))
                STEP_ON
            }
            WINDOW_UPDATE -> onWindowUpdate(b, stream, start, length)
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
    }

    private fun onHeaders(
        b: ReadBuffer,
        flags: Int,
        stream: Int,
        start: Int,
        end: Int,
    ): Int {
        if (stream == 0) return fail(H2Violation.Frame.WrongStreamZero)
        if (stream and 1 == 0 || isIdle(stream)) return fail(H2Violation.Frame.IdleStream)
        // The header block is still decoded below (the table must follow the encoder): only the reply differs.
        val closed = closedKind(stream, find(stream))
        if (closed != CLOSED_NOT) {
            val step = closedFrame(stream, find(stream), closed)
            if (step != STEP_ON) return step
        }
        var from = start
        var to = end
        if (flags and PADDED != 0) {
            if (to - from < 1) return fail(H2Violation.Frame.PadLengthMissing)
            val pad = b[from].toInt() and 0xFF
            from++
            if (pad > to - from) return fail(H2Violation.Frame.PaddingTooLong)
            to -= pad
        }
        if (flags and PRIORITY_FLAG != 0) {
            if (to - from < 5) return fail(H2Violation.Frame.FrameSizeForType)
            from += 5
        }
        if (flags and END_HEADERS != 0) return onBlock(b, from, to, stream, flags)
        if (to - from > block.capacity) return fail(H2Violation.Frame.HeaderBlockTooLarge)
        block.position(0)
        block.setLimit(block.capacity)
        block.write(b, from, to - from)
        inBlock = 1
        blockStream = stream
        blockFlags = flags
        return STEP_ON
    }

    private fun onContinuation(
        b: ReadBuffer,
        flags: Int,
        stream: Int,
        start: Int,
        end: Int,
    ): Int {
        if (inBlock == 0) return fail(H2Violation.Frame.ExpectedContinuation)
        if (end - start > block.remaining()) return fail(H2Violation.Frame.HeaderBlockTooLarge)
        block.write(b, start, end - start)
        if (flags and END_HEADERS == 0) return STEP_ON
        inBlock = 0
        return onBlock(block, 0, block.position(), stream, blockFlags)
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
        val decoded = decoder.decode(b, from, to, kind)
        if (decoded == HpackDecoder.OVERRUN) {
            return failBound(End.Overrun(HttpLimit.HeadBytes, settings.headLimits.maxHeadBytes.inWholeBytes))
        }
        if (decoded != HpackDecoder.OK) return fail(Rule.violations[decoded])
        if (slot === NoSlot || slot.receive == Receive.Done) return STEP_ON
        val endStream = flags and END_STREAM != 0
        if (decoder.malformed != HpackDecoder.NO_RULE) return streamError(slot, Rule.violations[decoder.malformed])
        if (slot.receive == Receive.Body) {
            if (!endStream) return streamError(slot, H2Violation.Message.UnexpectedHeaders)
            if (slot.expected >= 0 && slot.expected != slot.received) return streamError(slot, H2Violation.Message.ContentLength)
            completeResponse(slot, decoder.fields)
            return STEP_ON
        }
        val code = decoder.status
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
        val f = decoder.fields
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
        b: ReadBuffer,
        at: Int,
        length: Int,
        flags: Int,
        stream: Int,
    ): Int {
        val padded = flags and PADDED != 0
        if (padded && b.remaining() < FRAME_HEADER + 1) return STEP_MORE
        if (stream == 0) return fail(H2Violation.Frame.WrongStreamZero)
        if (isIdle(stream)) return fail(H2Violation.Frame.IdleStream)
        val slot = find(stream)
        var pad = 0
        if (padded) {
            if (length < 1) return fail(H2Violation.Frame.PadLengthMissing)
            pad = b[at + FRAME_HEADER].toInt() and 0xFF
            if (pad >= length) return fail(H2Violation.Frame.PaddingTooLong)
        }
        // §6.9.1: the whole payload, padding included, counts against both windows.
        if (length > connReceive) return fail(H2Violation.Flow.WindowExceeded)
        connReceive -= length
        b.position(at + FRAME_HEADER + if (padded) 1 else 0)
        var target: Slot = NoSlot
        val closed = closedKind(stream, slot)
        if (slot !== NoSlot && slot.receive != Receive.Done && slot.reset == Owed.No) {
            when {
                slot.receive == Receive.Head -> {
                    connConsumed += length
                    streamError(slot, H2Violation.Message.UnexpectedData)
                }
                length > slot.receiveWindow -> {
                    connConsumed += length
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
            connConsumed += length
            if (closed != CLOSED_NOT) {
                val step = closedFrame(stream, slot, closed)
                if (step != STEP_ON) return step
            }
        }
        if (target !== NoSlot && padded) {
            // The pad-length octet and the padding are never handed up: credit them now.
            connConsumed += 1 + pad
            target.consumed += 1 + pad
        }
        dataSlot = target
        dataLeft = length - pad - if (padded) 1 else 0
        padLeft = pad
        dataFlags = flags
        inData = 1
        return STEP_ON
    }

    private fun readData(
        input: Inlet,
        b: ReadBuffer,
    ): Int {
        if (dataLeft > 0) {
            val n = minOf(dataLeft, b.remaining())
            if (n == 0) return STEP_MORE
            val slot = dataSlot
            if (slot !== NoSlot && slot.receive == Receive.Body && slot.reset == Owed.No) {
                slot.received += n
                if (slot.expected >= 0 && slot.received > slot.expected) {
                    b.position(b.position() + n)
                    connConsumed += n
                    dataLeft -= n
                    streamError(slot, H2Violation.Message.ContentLength)
                    return STEP_ON
                }
                slot.flow.held += n
                slot.events.piece(input.keep(n, slot.flow.credit))
            } else {
                // Credited already: when the frame began, or when its stream was reset.
                b.position(b.position() + n)
            }
            dataLeft -= n
            if (dataLeft > 0) return STEP_MORE
        }
        if (padLeft > 0) {
            val n = minOf(padLeft, b.remaining())
            if (n == 0) return STEP_MORE
            b.position(b.position() + n)
            padLeft -= n
            if (padLeft > 0) return STEP_MORE
        }
        inData = 0
        val slot = dataSlot
        dataSlot = NoSlot
        if (dataFlags and END_STREAM != 0 && slot !== NoSlot && slot.receive == Receive.Body && slot.reset == Owed.No) {
            if (slot.expected >= 0 && slot.expected != slot.received) {
                streamError(slot, H2Violation.Message.ContentLength)
                return STEP_ON
            }
            completeResponse(slot, Fields.Empty)
        }
        return STEP_ON
    }

    private fun onSettings(
        b: ReadBuffer,
        flags: Int,
        stream: Int,
        start: Int,
        length: Int,
    ): Int {
        if (stream != 0) return fail(H2Violation.Frame.WrongStreamZero)
        if (flags and ACK != 0) {
            if (length != 0) return fail(H2Violation.Settings.SettingsAckWithPayload)
            watch.tell(Http2, Level.Info) { link -> H2SettingsAcked(link, H2Side.Peer) }
            if (ourAcked == Owed.No) {
                ourAcked = Owed.Yes
                decoder.sizeLimit = settings.headerTableSize.toIntClamped()
            }
            return STEP_ON
        }
        if (length % 6 != 0) return fail(H2Violation.Frame.FrameSizeForType)
        var i = start
        // Kept only for an observer that takes it.
        val seen = if (watch.wants(Http2, Level.Info)) ArrayList<H2Setting>(length / 6) else null
        while (i < start + length) {
            val id = ((b[i].toInt() and 0xFF) shl 8) or (b[i + 1].toInt() and 0xFF)
            val value = b.getInt(i + 2).toLong() and 0xFFFF_FFFFL
            i += 6
            seen?.add(H2Setting(H2SettingId(id), value))
            when (id) {
                SETTINGS_HEADER_TABLE_SIZE -> encoder.peerTableSize(value)
                SETTINGS_ENABLE_PUSH -> if (value != 0L) return fail(H2Violation.Settings.SettingValue)
                SETTINGS_MAX_CONCURRENT_STREAMS -> peerMaxStreams = value
                SETTINGS_INITIAL_WINDOW_SIZE -> {
                    if (value > MAX_WINDOW) return fail(H2Violation.Flow.WindowOverflow)
                    val delta = value - peerInitialWindow
                    peerInitialWindow = value
                    for (slot in slots) {
                        if (slot.id == 0) continue
                        slot.sendWindow += delta
                        if (slot.sendWindow > MAX_WINDOW) return fail(H2Violation.Flow.WindowOverflow)
                    }
                }
                SETTINGS_MAX_FRAME_SIZE -> {
                    if (value !in H2Settings.MIN_FRAME..H2Settings.MAX_FRAME) return fail(H2Violation.Settings.SettingValue)
                    peerMaxFrame = value.toInt()
                }
                SETTINGS_ENABLE_CONNECT_PROTOCOL -> {
                    // RFC 8441 §3: 0 or 1; an endpoint MUST NOT send 0 after it sent 1.
                    if (value > 1L) return fail(H2Violation.Settings.SettingValue)
                    if (value == 0L && connectProtocol == H2ConnectProtocol.Enabled) return fail(H2Violation.Settings.SettingValue)
                    connectProtocol = if (value == 1L) H2ConnectProtocol.Enabled else H2ConnectProtocol.Disabled
                }
                else -> Unit // SETTINGS_MAX_HEADER_LIST_SIZE is advisory; unknown ids are ignored (§6.5.2).
            }
        }
        peerSettings = Owed.Yes
        // RFC 8441 §3: the parameter's initial value is 0, so the first SETTINGS without it says "not enabled".
        if (connectProtocol == H2ConnectProtocol.Unknown) connectProtocol = H2ConnectProtocol.Disabled
        acksOwed++
        if (seen != null) watch.tell(Http2, Level.Info) { link -> H2SettingsSent(link, H2Side.Peer, seen) }
        return STEP_ON
    }

    private fun onGoAway(
        b: ReadBuffer,
        stream: Int,
        start: Int,
        length: Int,
    ): Int {
        if (stream != 0) return fail(H2Violation.Frame.WrongStreamZero)
        if (length < 8) return fail(H2Violation.Frame.FrameSizeForType)
        val last = b.getInt(start) and 0x7FFF_FFFF
        val code = H2Code.decode(b.getInt(start + 4).toLong() and 0xFFFF_FFFFL)
        val reason = reasonOf(b, start + 8, start + length)
        goAway = End.PeerClosed(code, reason)
        if (last < goAwayLast) goAwayLast = last
        if (conn == Conn.Open || conn == Conn.Preface) conn = Conn.Draining
        val refused = End.PeerReset(H2Code.RefusedStream)
        var cut = 0
        // §6.8: streams above the last id were not processed; any method may be sent again.
        for (slot in slots) {
            if (slot.id > goAwayLast) {
                if (slot.receive != Receive.Done) endExchange(slot, refused)
                release(slot)
                cut++
            }
        }
        watch.tell(Http2, Level.Warning) { link -> H2GoAwayReceived(link, goAwayLast.toLong(), code, cut) }
        return STEP_ON
    }

    private fun onWindowUpdate(
        b: ReadBuffer,
        stream: Int,
        start: Int,
        length: Int,
    ): Int {
        if (length != 4) return fail(H2Violation.Frame.FrameSizeForType)
        val increment = b.getInt(start).toLong() and 0x7FFF_FFFFL
        if (stream == 0) {
            if (increment == 0L) return fail(H2Violation.Flow.ZeroWindowIncrement)
            connSend += increment
            if (connSend > MAX_WINDOW) return fail(H2Violation.Flow.WindowOverflow)
            return STEP_ON
        }
        if (isIdle(stream)) return fail(H2Violation.Frame.IdleStream)
        val slot = find(stream)
        if (slot === NoSlot || slot.reset == Owed.Yes) return STEP_ON
        if (increment == 0L) return streamError(slot, H2Violation.Flow.ZeroWindowIncrement)
        slot.sendWindow += increment
        if (slot.sendWindow > MAX_WINDOW) return streamError(slot, H2Violation.Flow.WindowOverflow)
        return STEP_ON
    }

    private fun onReset(
        slot: Slot,
        code: H2Code,
    ) {
        watch.tell(Http2, Level.Warning) { link -> H2StreamReset(Where.Stream(link, slot.id.toLong()), H2Side.Peer, code) }
        if (slot.receive != Receive.Done) endExchange(slot, End.PeerReset(code))
        notePeerClosed(slot.id, reset = true)
        // A reset after a whole response (NO_ERROR: §8.1) only stops the request's content.
        slot.send = Send.Done
        slot.receive = Receive.Done
        slot.reset = Owed.No
        release(slot)
    }

    private fun peerFinishedAt(
        unread: Long,
        expected: Long,
    ): Want {
        if (inData != 0 || inBlock != 0 || unread > 0) {
            val got = unread
            return failBound(End.Truncated(H2Frame.Frame, maxOf(expected, got + 1), got)).let { stopped() }
        }
        // The server finished between frames: no stream in flight can complete now.
        peerFinished = Owed.Yes
        endAll(endLost)
        return Want.More
    }

    // ── frames out ───────────────────────────────────────────────────────────────────────────────────────────────

    private fun writePreface(out: Outlet): Boolean {
        val update = settings.connectionWindow.toIntClamped() - H2Settings.DEFAULT_WINDOW
        val need = PREFACE.length + FRAME_HEADER + 6 * 5 + if (update > 0) FRAME_HEADER + 4 else 0
        val w = out.buffer()
        if (w.remaining() < need) return false
        for (c in PREFACE) w.writeByte(c.code.toByte())
        watch.tell(Http2, Level.Info) { link ->
            H2SettingsSent(
                link,
                H2Side.Us,
                listOf(
                    H2Setting(H2SettingId(SETTINGS_ENABLE_PUSH), 0),
                    H2Setting(H2SettingId(SETTINGS_INITIAL_WINDOW_SIZE), settings.streamWindow.toIntClamped().toLong()),
                    H2Setting(H2SettingId(SETTINGS_MAX_FRAME_SIZE), settings.maxFrameSize.toIntClamped().toLong()),
                    H2Setting(H2SettingId(SETTINGS_HEADER_TABLE_SIZE), settings.headerTableSize.toIntClamped().toLong()),
                    H2Setting(
                        H2SettingId(SETTINGS_MAX_HEADER_LIST_SIZE),
                        settings.headLimits.maxHeadBytes
                            .toIntClamped()
                            .toLong(),
                    ),
                ),
            )
        }
        frameHeader(w, 6 * 5, SETTINGS, 0, 0)
        setting(w, SETTINGS_ENABLE_PUSH, 0)
        setting(w, SETTINGS_INITIAL_WINDOW_SIZE, settings.streamWindow.toIntClamped())
        setting(w, SETTINGS_MAX_FRAME_SIZE, settings.maxFrameSize.toIntClamped())
        setting(w, SETTINGS_HEADER_TABLE_SIZE, settings.headerTableSize.toIntClamped())
        setting(w, SETTINGS_MAX_HEADER_LIST_SIZE, settings.headLimits.maxHeadBytes.toIntClamped())
        if (update > 0) {
            frameHeader(w, 4, WINDOW_UPDATE, 0, 0)
            w.writeInt(update)
        }
        // Until the server acknowledges, it may encode with the default table (RFC 7541 §4.2, RFC 9113 §6.5.3).
        decoder.sizeLimit = maxOf(settings.headerTableSize.toIntClamped(), DEFAULT_TABLE)
        return true
    }

    // Answers false when the link had no room for everything owed.
    private fun writeControl(
        out: Outlet,
        now: Nanos,
    ): Boolean {
        collectCredit()
        while (acksOwed > 0) {
            val w = out.buffer()
            if (w.remaining() < FRAME_HEADER) return false
            frameHeader(w, 0, SETTINGS, ACK, 0)
            acksOwed--
            watch.tell(Http2, Level.Info) { link -> H2SettingsAcked(link, H2Side.Us) }
        }
        while (pongCount > 0) {
            val w = out.buffer()
            if (w.remaining() < FRAME_HEADER + 8) return false
            frameHeader(w, 8, PING, ACK, 0)
            w.writeLong(pongs[pongFirst])
            pongFirst = (pongFirst + 1) % PONGS
            pongCount--
        }
        if (ping == PingState.Owed) {
            val w = out.buffer()
            if (w.remaining() < FRAME_HEADER + 8) return false
            probePayload++
            frameHeader(w, 8, PING, 0, 0)
            w.writeLong(probePayload)
            ping = PingState.Sent
            pingSentAt = now.raw
            watch.tell(Http2, Level.Info) { link -> H2PingSent(link) }
            probeAt = now.after(settings.pingWait).raw
        }
        // Half the window owed back, as usual; or, once held pieces pin part of the window, as much owed as the server has
        // left, so the part they pin never stops the other streams.
        if (connConsumed > 0 && connConsumed >= minOf(settings.connectionWindow.inWholeBytes / 2L, connReceive)) {
            val w = out.buffer()
            if (w.remaining() < FRAME_HEADER + 4) return false
            frameHeader(w, 4, WINDOW_UPDATE, 0, 0)
            w.writeInt(connConsumed.toInt())
            connReceive += connConsumed
            connConsumed = 0
        }
        while (owedClosedCount > 0) {
            val w = out.buffer()
            if (w.remaining() < FRAME_HEADER + 4) return false
            frameHeader(w, 4, RST_STREAM, 0, owedClosed[--owedClosedCount])
            w.writeInt(H2Code.StreamClosed.wire.toInt())
        }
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
        val which = if (connSend <= 0) H2Window.Connection else H2Window.Stream
        if (blocked && slot.stalledAt == NOT_STALLED) {
            slot.stalledAt = nowRaw
            slot.stalledOn = which
            watch.tell(Http2, Level.Warning) { link -> H2WindowStalled(Where.Stream(link, slot.id.toLong()), which) }
        } else if (!blocked && slot.stalledAt != NOT_STALLED) {
            val took = (nowRaw - slot.stalledAt).nanoseconds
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
        encoder.begin()
        if (extended === NoExtended) encodeRequest(request) else encodeExtended(extended)
        encoder.end()
        writeBlock(out, slot.id, if (endStream) END_STREAM else 0)
        slot.send = if (endStream) Send.Done else Send.Content
        return true
    }

    private fun encodeRequest(request: RequestHead) {
        val method = request.method
        when (method) {
            Method.Get -> encoder.pseudo(HpackStatic.METHOD, HpackStatic.METHOD_GET, "", false)
            Method.Post -> encoder.pseudo(HpackStatic.METHOD, HpackStatic.METHOD_POST, "", false)
            else -> encoder.pseudo(HpackStatic.METHOD, 0, method.token, true)
        }
        val target = request.target.text
        when (request.targetForm) {
            TargetForm.Absolute -> {
                val colon = target.indexOf(':')
                val schemeText = target.substring(0, colon).lowercase()
                encodeScheme(schemeText)
                val authorityStart = colon + 3
                var pathStart = target.indexOf('/', authorityStart)
                if (pathStart < 0) pathStart = target.length
                encoder.pseudo(HpackStatic.AUTHORITY, 0, target.substring(authorityStart, pathStart), true)
                val path = if (pathStart == target.length) "/" else target.substring(pathStart)
                encoder.pseudo(HpackStatic.PATH, if (path == "/") HpackStatic.PATH_ROOT else 0, path, false)
            }
            else -> {
                encodeScheme(scheme.text)
                encodeAuthority(request.fields)
                encoder.pseudo(HpackStatic.PATH, if (target == "/") HpackStatic.PATH_ROOT else 0, target, false)
            }
        }
        val fields = request.fields
        for (i in 0 until fields.size) {
            if (fields.nameIs(i, FieldNames.Host)) continue
            encoder.field(fields, i)
        }
    }

    // RFC 8441 §4: :method CONNECT, :protocol, :scheme, :path and :authority, then the fields. No Host: :authority is the authority.
    private fun encodeExtended(connect: ExtendedConnect) {
        encoder.pseudo(HpackStatic.METHOD, 0, Method.Connect.token, true)
        encoder.pseudoNamed(PROTOCOL_PSEUDO, connect.protocol.text)
        encodeScheme(connect.scheme.text)
        val path = connect.path.text
        encoder.pseudo(HpackStatic.PATH, if (path == "/") HpackStatic.PATH_ROOT else 0, path, false)
        encoder.pseudo(HpackStatic.AUTHORITY, 0, connect.authority.text, true)
        val fields = connect.fields
        for (i in 0 until fields.size) {
            if (fields.nameIs(i, FieldNames.Host)) continue
            encoder.field(fields, i)
        }
    }

    private fun encodeScheme(text: String) {
        when (text) {
            "https" -> encoder.pseudo(HpackStatic.SCHEME, HpackStatic.SCHEME_HTTPS, text, false)
            "http" -> encoder.pseudo(HpackStatic.SCHEME, HpackStatic.SCHEME_HTTP, text, false)
            else -> encoder.pseudo(HpackStatic.SCHEME, 0, text, false)
        }
    }

    // :authority from Host (§8.3.1): the request's own authority, when it has one.
    private fun encodeAuthority(fields: Fields) {
        for (i in 0 until fields.size) {
            if (!fields.nameIs(i, FieldNames.Host)) continue
            encoder.pseudoValue(HpackStatic.AUTHORITY, fields, i)
            return
        }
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
            encoder.begin()
            for (i in 0 until trailers.size) encoder.field(trailers, i)
            encoder.end()
            writeBlock(out, slot.id, END_STREAM)
        }
        slot.send = Send.Done
        return Put.Taken
    }

    // What the stream may send now: both windows and the server's frame size.
    private fun allowed(slot: Slot): Int {
        val window = minOf(slot.sendWindow, connSend)
        if (window <= 0) return 0
        return minOf(window, peerMaxFrame.toLong()).toInt()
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
        connSend -= n
    }

    // Whether a block of at most [bound] octets fits now, as HEADERS and CONTINUATION frames.
    private fun fitsBlock(
        out: Outlet,
        bound: Int,
    ): Boolean = out.buffer().remaining() >= bound + FRAME_HEADER * (bound / peerMaxFrame + 1)

    private fun writeBlock(
        out: Outlet,
        stream: Int,
        endStream: Int,
    ) {
        val block = encoder.block
        val total = block.remaining()
        val w = out.buffer()
        var at = 0
        var type = HEADERS
        while (true) {
            val n = minOf(total - at, peerMaxFrame)
            val last = at + n == total
            val flags = (if (last) END_HEADERS else 0) or (if (type == HEADERS) endStream else 0)
            frameHeader(w, n, type, flags, stream)
            w.write(block, at, n)
            at += n
            if (last) return
            type = CONTINUATION
        }
    }

    private fun writeGoAway(
        out: Outlet,
        code: H2Code,
    ): Boolean {
        val w = out.buffer()
        if (w.remaining() < FRAME_HEADER + 8) return false
        frameHeader(w, 8, GOAWAY, 0, 0)
        w.writeInt(0) // no server-opened stream was ever accepted
        w.writeInt(code.wire.toInt())
        watch.tell(Http2, Level.Warning) { link -> H2GoAwaySent(link, code) }
        return true
    }

    private fun failFlush(
        out: Outlet,
        now: Nanos,
    ): Next {
        // Our direction already finished in order (GOAWAY written, Finished cut): the outlet takes nothing more.
        if (closedInOrder == Owed.Yes) {
            conn = Conn.Failed
            return Next.abort(failCode)
        }
        if (!writeGoAway(out, failCode)) return Next.Idle
        out.cut(Mark.Finished)
        conn = Conn.Failed
        closeAt = now.after(settings.closeWait).raw
        return Next.wakeAt(Nanos(closeAt))
    }

    private fun deadlines(now: Nanos): Next {
        var at = Long.MAX_VALUE
        if (peerSettings == Owed.No || ourAcked == Owed.No) {
            if (now.raw >= settingsAt) {
                failBound(End.Lost(LossKind.HandshakeUnanswered)).discard() // the server's preface, or its ACK of ours
                failCode = H2Code.SettingsTimeout
                return Next.abort(failCode)
            }
            at = settingsAt
        }
        if (ping == PingState.Sent) {
            if (now.raw >= probeAt) {
                failBound(End.Lost(LossKind.KeepAliveUnanswered)).discard()
                return Next.abort(failCode)
            }
            if (probeAt < at) at = probeAt
        }
        return if (at == Long.MAX_VALUE) Next.Idle else Next.wakeAt(Nanos(at))
    }

    // ── streams ──────────────────────────────────────────────────────────────────────────────────────────────────

    private fun completeResponse(
        slot: Slot,
        trailers: Fields,
    ) {
        slot.receive = Receive.Done
        notePeerClosed(slot.id, reset = false)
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
            connConsumed += dataLeft
            dataSlot = NoSlot
        }
    }

    // The response did not complete: what the caller still holds of it is the connection's again now (Netty's rule on
    // a stream's close), so a reset stream's pieces never hold the connection's window; their releases credit nothing.
    private fun endExchange(
        slot: Slot,
        end: End,
    ) {
        connConsumed += slot.flow.returnAll()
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
            if (flow.connection == ConnCredit.OnRelease) connConsumed += released
            if (slot.receive == Receive.Body && slot.reset == Owed.No) slot.consumed += released
        }
        var i = 0
        while (i < heldFlows.size) {
            val flow = heldFlows[i]
            val released = flow.credit.take().inWholeBytes
            flow.held -= released
            if (flow.connection == ConnCredit.OnRelease) connConsumed += released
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

    // §5.1, closed: the streams whose response the peer finished (END_STREAM) or reset, newest last, bounded: an id is stored as
    // is when the peer finished it and negated when the peer reset it. Written once per stream that ends and read only when a
    // frame names a stream with no live response, so the frame path pays nothing. What a frame other than PRIORITY, WINDOW_UPDATE
    // or RST_STREAM on such a stream earns: after END_STREAM on a stream both sides ended, a connection error of STREAM_CLOSED;
    // after the peer's RST_STREAM, or while only the peer's side ended, a stream error of STREAM_CLOSED. A stream this side reset
    // is in neither list: its frames in flight are ignored (their window credited). So is an id that fell out of the bounded
    // list (older than the last PEER_CLOSED finished streams): that is ignored too, which §5.1 allows a closed stream's late
    // frames, and costs no connection.
    private val peerClosed = IntArray(PEER_CLOSED)
    private var peerClosedAt = 0

    // Streams whose peer frame earned a stream error with no slot left to carry the RST_STREAM(STREAM_CLOSED): written by the
    // next flush. More than OWED_CLOSED of them unflushed is a peer flooding a closed stream: it fails the connection.
    private val owedClosed = IntArray(OWED_CLOSED)
    private var owedClosedCount = 0

    private fun notePeerClosed(
        stream: Int,
        reset: Boolean,
    ) {
        peerClosed[peerClosedAt] = if (reset) -stream else stream
        peerClosedAt = (peerClosedAt + 1) % PEER_CLOSED
    }

    private fun closedKind(
        stream: Int,
        slot: Slot,
    ): Int {
        if (slot !== NoSlot) return if (slot.receive == Receive.Done && slot.reset == Owed.No) CLOSED_STREAM else CLOSED_NOT
        for (id in peerClosed) {
            if (id == stream) return CLOSED_CONNECTION
            if (id == -stream) return CLOSED_STREAM
        }
        return CLOSED_NOT
    }

    private fun closedFrame(
        stream: Int,
        slot: Slot,
        kind: Int,
    ): Int {
        if (kind == CLOSED_CONNECTION) return fail(H2Violation.Frame.StreamClosed)
        if (slot !== NoSlot) return streamError(slot, H2Violation.Frame.StreamClosed)
        if (owedClosedCount == OWED_CLOSED) return fail(H2Violation.Frame.StreamClosed)
        owedClosed[owedClosedCount++] = stream
        return STEP_ON
    }

    // ── failing ──────────────────────────────────────────────────────────────────────────────────────────────────

    private fun failNow(why: H2Violation): Want {
        fail(why).discard()
        return stopped()
    }

    private fun fail(why: H2Violation): Int {
        failCode = why.code
        return failBound(why)
    }

    private fun failBound(end: End.Broke): Int {
        if (conn == Conn.Failing || conn == Conn.Failed) return STEP_FAILED
        if (end is End.Truncated || end is End.Overrun) failCode = H2Code.ProtocolError
        watch.tell(Http2, Level.Problem) { link -> H2Refused(link, end) }
        failure = end
        conn = Conn.Failing
        inData = 0
        inBlock = 0
        endAll(end)
        return STEP_FAILED
    }

    private fun stopped(): Want = Want.stop(failCode)

    private fun checkRequest(fields: Fields): Long {
        var length = -1L
        for (i in 0 until fields.size) {
            when {
                fields.nameIs(i, FieldNames.Connection) ||
                    fields.nameIs(i, FieldNames.KeepAlive) ||
                    fields.nameIs(i, FieldNames.ProxyConnection) ||
                    fields.nameIs(i, FieldNames.TransferEncoding) ||
                    fields.nameIs(i, FieldNames.Upgrade) -> throw ConnectionSpecificField(fields.name(i))
                fields.nameIs(i, FieldNames.Te) ->
                    if (!fields.valueBytes(i) { b, from, to -> isTrailers(b, from, to) }) throw ConnectionSpecificField(fields.name(i))
                fields.nameIs(i, FieldNames.ContentLength) -> {
                    val one = fields.valueBytes(i) { b, from, to -> ContentLength.read(b, from, to).fold({ it }, { -1L }) }
                    if (one < 0 || (length >= 0 && one != length)) throw ContentLengthMismatch(length, one)
                    length = one
                }
            }
        }
        return length
    }

    private fun checkTrailers(fields: Fields) {
        for (i in 0 until fields.size) {
            if (fields.nameIs(i, FieldNames.Connection) ||
                fields.nameIs(i, FieldNames.TransferEncoding) ||
                fields.nameIs(i, FieldNames.Upgrade) ||
                fields.nameIs(i, FieldNames.KeepAlive) ||
                fields.nameIs(i, FieldNames.ProxyConnection)
            ) {
                throw ConnectionSpecificField(fields.name(i))
            }
        }
    }

    private companion object {
        const val PREFACE = "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n"
        const val FRAME_HEADER = 9
        const val MAX_STREAM_ID = Int.MAX_VALUE
        const val MAX_WINDOW = Int.MAX_VALUE.toLong()
        const val DEFAULT_TABLE = 4096
        const val ENCODER_TABLE = 4096
        const val PONGS = 16
        const val BAD_LENGTH = -2L

        const val DATA = 0x0
        const val HEADERS = 0x1
        const val PRIORITY = 0x2
        const val RST_STREAM = 0x3
        const val SETTINGS = 0x4
        const val PUSH_PROMISE = 0x5
        const val PING = 0x6
        const val GOAWAY = 0x7
        const val WINDOW_UPDATE = 0x8
        const val CONTINUATION = 0x9
        const val PEER_CLOSED = 32
        const val OWED_CLOSED = 8
        const val CLOSED_NOT = 0
        const val CLOSED_CONNECTION = 1
        const val CLOSED_STREAM = 2

        const val END_STREAM = 0x1
        const val ACK = 0x1
        const val END_HEADERS = 0x4
        const val PADDED = 0x8
        const val PRIORITY_FLAG = 0x20

        const val SETTINGS_HEADER_TABLE_SIZE = 0x1
        const val SETTINGS_ENABLE_PUSH = 0x2
        const val SETTINGS_MAX_CONCURRENT_STREAMS = 0x3
        const val SETTINGS_INITIAL_WINDOW_SIZE = 0x4
        const val SETTINGS_MAX_FRAME_SIZE = 0x5
        const val SETTINGS_MAX_HEADER_LIST_SIZE = 0x6

        /** RFC 8441 §3. */
        const val SETTINGS_ENABLE_CONNECT_PROTOCOL = 0x8
        const val PROTOCOL_PSEUDO = ":protocol"

        const val STEP_MORE = 0
        const val STEP_ON = 1
        const val STEP_FAILED = 2

        val CONTENT_LENGTH = FieldNames.idOf(FieldNames.ContentLength)

        fun frameHeader(
            w: WriteBuffer,
            length: Int,
            type: Int,
            flags: Int,
            stream: Int,
        ) {
            w.writeByte((length ushr 16).toByte())
            w.writeByte((length ushr 8).toByte())
            w.writeByte(length.toByte())
            w.writeByte(type.toByte())
            w.writeByte(flags.toByte())
            w.writeInt(stream)
        }

        fun setting(
            w: WriteBuffer,
            id: Int,
            value: Int,
        ) {
            w.writeShort(id.toShort())
            w.writeInt(value)
        }

        // An upper bound on the HPACK block of [request]: every string raw, every integer at its longest.
        fun extendedBound(connect: ExtendedConnect): Int =
            96 + connect.protocol.text.length + connect.path.text.length + connect.authority.text.length + fieldsBound(connect.fields)

        fun requestBound(request: RequestHead): Int =
            64 + request.method.token.length + request.target.text.length + fieldsBound(request.fields)

        fun fieldsBound(fields: Fields): Int {
            var n = 0
            for (i in 0 until fields.size) {
                n += 12 + fields.name(i).text.length
                n += fields.valueBytes(i) { _, from, to -> to - from }
            }
            return n
        }

        fun isTrailers(
            b: ReadBuffer,
            from: Int,
            to: Int,
        ): Boolean {
            val t = "trailers"
            if (to - from != t.length) return false
            for (i in t.indices) if ((b[from + i].toInt() or 0x20) != t[i].code) return false
            return true
        }

        // The GOAWAY debug data as the peer's reason: an owned copy (an end outlives the turn), none when empty.
        fun reasonOf(
            b: ReadBuffer,
            from: Int,
            to: Int,
        ): PeerReason {
            if (to == from) return PeerReason.None
            val at = b.position()
            val limit = b.limit()
            b.position(from)
            b.setLimit(to)
            val reason = peerReasonOf(b)
            b.setLimit(limit)
            b.position(at)
            return reason
        }

        fun Put.discard() = Unit

        fun Boolean.discard() = Unit

        fun Int.discard() = Unit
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

private enum class Conn { Preface, Open, Draining, Closing, Closed, Failing, Failed, Ended, EndedFailed }

private enum class Send { Head, Content, Done }

private enum class Receive { Head, Body, Done }

private enum class Owed { No, Yes }

private enum class PingState { None, Owed, Sent }

/** Where a flow's released octets go for the connection: credited as released, or already given back. */
private enum class ConnCredit { OnRelease, Returned }

/**
 * One stream's octets handed up and not yet seen released. The caller's releases add to [credit] on any thread; the
 * lane takes them. Outlives its stream while pieces are held, so a late release never credits the stream after it.
 */
private class Flow {
    val credit = Credit()
    var held = 0L
    var connection = ConnCredit.OnRelease

    // Lane: gives back to the connection, once, every octet still held or released and not taken; later releases
    // only count down [held].
    fun returnAll(): Long {
        if (connection == ConnCredit.Returned) return 0
        connection = ConnCredit.Returned
        // Handed up and not yet credited: released and untaken, or still held.
        val owed = held
        held -= credit.take().inWholeBytes
        return owed
    }
}

/** One stream of the connection: free while [id] is 0. */
private class Slot {
    var id = 0
    var request: RequestHead = NoRequest.head

    // RFC 8441: set when the stream is an extended CONNECT tunnel; [NoExtended] for a request.
    var extended: ExtendedConnect = NoExtended
    var content: RequestContent = RequestContent.None
    var events: ResponseEvents<ReceivedHead> = NoEvents
    var send = Send.Done
    var receive = Receive.Done
    var reset = Owed.No
    var resetCode: H2Code = H2Code.NoError
    var sendWindow = 0L
    var receiveWindow = 0L
    var consumed = 0L
    var flow = Flow()
    var declared = -1L
    var offered = 0L

    // The handle of the content piece the windows hold back (owned: closed once sent, or when the stream goes), and how
    // much of it has gone ahead in frames already.
    var pending = 0L
    var pendingSent = 0
    var hasPending = Owed.No
    var noContent = Owed.No
    var expected = -1L
    var received = 0L

    // When it began to wait for a send window (a time of the connection's clock), and which one; [NOT_STALLED] when it does not.
    var stalledAt = NOT_STALLED
    var stalledOn = H2Window.Stream
}

private const val NOT_STALLED = -1L

private val NoSlot = Slot()

private object NoEvents : ResponseEvents<ReceivedHead> {
    override fun head(response: ReceivedHead) = Unit

    override fun piece(content: ByteSegments) = content.close()

    override fun ended(
        end: End,
        trailers: Fields,
    ) = Unit
}

private object NoOutlet : Outlet {
    override fun buffer(): WriteBuffer = throw NoExchangeOutlet()

    override fun cut(mark: Mark): Unit = throw NoExchangeOutlet()

    override fun link(
        body: ByteSegments,
        mark: Mark,
    ): Put = throw NoExchangeOutlet()
}

private object NoRequest {
    val head: RequestHead =
        RequestHead(Method.Get, com.ditchoom.http.RequestTarget.Root, HttpVersion.Http2, Fields.Empty)
}

/** A slot was asked for with every slot taken: send's own check failed (a bug here, never the caller's). */
internal class NoFreeSlot : IllegalStateException()

// [count] bytes of [segments] from byte [from] on, copied into [to]: a frame the windows cut out of a held-back piece.
private fun copyRange(
    segments: ByteSegments,
    from: Int,
    count: Int,
    to: WriteBuffer,
) {
    var skip = from
    var left = count
    segments.forEachRun { run ->
        if (left == 0) return@forEachRun
        val size = run.remaining()
        if (skip >= size) {
            skip -= size
            return@forEachRun
        }
        val start = run.position() + skip
        val take = minOf(size - skip, left)
        to.write(run, start, take)
        skip = 0
        left -= take
    }
}
