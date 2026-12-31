@file:OptIn(com.ditchoom.buffer.InternalBufferApi::class)

package com.ditchoom.websocket

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.Utf8
import com.ditchoom.buffer.Utf8Checked
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.forEachRunInPlace
import com.ditchoom.buffer.writeText
import com.ditchoom.http.MessageContent
import com.ditchoom.http.ResponseEvents
import com.ditchoom.http.h1.H1Client
import com.ditchoom.http.h1.H1Settings
import com.ditchoom.http.h1.ReceivedResponse
import com.ditchoom.http.retryAfter
import com.ditchoom.outcome.CodeDecoder
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Limit
import com.ditchoom.outcome.LossKind
import com.ditchoom.outcome.PeerReason
import com.ditchoom.sansio.Credit
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.Inlet
import com.ditchoom.sansio.LaneWake
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Next
import com.ditchoom.sansio.Outlet
import com.ditchoom.sansio.Probe
import com.ditchoom.sansio.Put
import com.ditchoom.sansio.RandomSource
import com.ditchoom.sansio.Want
import com.ditchoom.sansio.peerReasonOf

/**
 * The client side of one WebSocket connection (RFC 6455, permessage-deflate RFC 7692) as a sans-io [Machine] that
 * carries [above]: bytes and time in, bytes and the machine above's events out.
 *
 * - The upgrade goes through http1's [H1Client.upgrade]; [above] first flushes after a valid 101, under
 *   [WsRequest.handshakeWithin].
 * - Inbound: [above] reads message payloads (unmasked, inflated, text checked as UTF-8 byte by byte) with
 *   [Mark.EndOfMessage] at each message's end. A whole uncompressed frame is offered in place, no copy; a message the
 *   machine leaves unread across a frame boundary, and every inflated byte, live in the carrier's own bytes.
 * - Outbound: what [above] writes is framed per [WsRequest.boundary], deflated when negotiated, and masked into the
 *   link's room (a copy: the caller's bytes are never masked in place, so a body kept for resend stays intact).
 * - Pings are answered, a [Probe] pings, `cut(Mark.Finished)` closes in order; the end reaches [above] as an [End] (or, for a refused upgrade, a [WsRefusal]).
 */
internal class WsCarrier(
    private val above: Machine,
    private val request: WsRequest,
    private val codes: CodeDecoder,
    private val maxMessageBytes: Long,
    private val maxQueuedSendBytes: Long,
    private val factory: BufferFactory,
    private val random: RandomSource,
    /** The link's lane wake: a credit for bytes this carrier holds itself is handed back on it. */
    override val wake: LaneWake,
) : Machine,
    Probe,
    WsMessages,
    WsTextProofs {
    private val h1 = H1Client(H1Settings.Default, factory)
    private val headMemory = Remembering(factory)
    private val key = newWebSocketKey(random)
    private val expectedAccept = context(factory) { acceptFor(key) }
    private var now = Nanos(0)
    private var phase = P_START
    private var handshakeAt = NEVER

    // How the link ends for [above]; decided as soon as it is known, delivered once at [onEnd].
    private var verdict: Failure? = null
    private var delivered = false
    private var refusal: WsRefusal? = null
    private var handshakeEnd: Failure? = null

    // ── negotiated ──────────────────────────────────────────────────────────────────────────────────────────────
    private var inflater: WsInflater? = null
    private var inboundTakeover = Takeover.Kept
    private var deflater: WsDeflater? = null
    private var outboundTakeover = Takeover.Kept

    // ── inbound ─────────────────────────────────────────────────────────────────────────────────────────────────
    private var rx = RX_HEADER
    private var frameOpcode = 0
    private var frameFin = false
    private var frameLeft = 0L
    private var frameLength = 0L
    private var frameDone = 0L
    private var validated = 0L
    private var msgOpen = false
    private var msgKind = WsKind.Binary
    private var msgCompressed = false
    private var msgBytes = 0L
    private var curKind = WsKind.Binary
    private val utf8 = PieceChecker()

    // Text is checked as UTF-8 unless the app tolerates InvalidUtf8: then the check is skipped, nothing is inspected or reported.
    private val checksText = !request.peer.tolerance.allows(WsViolation.InvalidUtf8)
    private val reasonUtf8 = PieceChecker()
    private var pending: Growable? = null
    private var aboveWants = A_MORE

    // What the machine above held back that is not at the link, to offer again once it takes bytes again.
    private var owed = OFFER_NOTHING
    private var paused = Pause.No
    private var inbound = IN_OPEN
    private var peerCode = 1005
    private var peerReason: PeerReason = PeerReason.None
    private val keptPool = KeptPool(factory, wake)

    // ── outbound ────────────────────────────────────────────────────────────────────────────────────────────────
    private var up: Growable? = null
    private var tail: PlatformBuffer? = null
    private var z: Growable? = null
    private var lent = false
    private var unsealedAt = 0
    private var sendKind: WsKind = request.kind
    private var msgOutOpen = false
    private val frameEnds = IntArray(FRAME_SLOTS)
    private val frameHeads = IntArray(FRAME_SLOTS)
    private var framesHead = 0
    private var framesCount = 0
    private var txAt = 0
    private var txHeaderDone = false
    private var txMask = 0
    private var txSent = 0
    private var output = OUT_OPEN
    private var closeCode = 1000
    private val closeBody: PlatformBuffer = factory.allocate(MAX_CONTROL.bytes)
    private var closeBodyLength = 0
    private var closeAt = NEVER
    private val pongs: PlatformBuffer = factory.allocate((MAX_CONTROL * PONG_SLOTS).bytes)
    private val pongLengths = IntArray(PONG_SLOTS)
    private var pongHead = 0
    private var pongCount = 0
    private var pingOwed = false
    private var pingAt = NEVER
    private var abortOwed = false

    // ── WsMessages ──────────────────────────────────────────────────────────────────────────────────────────────

    override val receiving: WsKind get() = curKind

    override val textCheck: WsTextCheck get() = if (checksText) WsTextCheck.Checked else WsTextCheck.Tolerated

    override val textProof: Utf8Checked get() = if (checksText && curKind == WsKind.Text) utf8.proof else Utf8Checked.Empty

    override fun pause() {
        paused = Pause.Reader
        aboveWants = A_HOLD
    }

    override fun resume() {
        paused = Pause.No
        if (aboveWants == A_HOLD) aboveWants = A_MORE
    }

    override fun sending(kind: WsKind) {
        sendKind = kind
    }

    override fun closeWith(
        code: SendableCloseCode,
        reason: CloseReason,
    ) {
        closeCode = code.raw
        closeBody.resetForWrite()
        closeBody.writeShort(code.raw.toShort())
        closeBody.writeText(reason.text, Utf8.Lenient)
        closeBodyLength = closeBody.position()
    }

    override fun probe(now: Nanos) {
        if (phase != P_OPEN || output != OUT_OPEN) return
        pingOwed = true
        pingAt = deadline(now.raw, request.probeWithin)
    }

    // ── Machine ─────────────────────────────────────────────────────────────────────────────────────────────────

    override fun onBytes(
        input: Inlet,
        mark: Mark,
        now: Nanos,
    ): Want {
        this.now = now
        return h1.onBytes(input, mark, now)
    }

    override fun onFlush(
        out: Outlet,
        now: Nanos,
    ): Next {
        this.now = now
        if (abortOwed) return Next.abort(ABORT)
        if (phase == P_START) {
            phase = P_HANDSHAKE
            handshakeAt = deadline(now.raw, request.handshakeWithin)
            val begun = h1.upgrade(context(headMemory) { upgradeHead(request, key) }, MessageContent.None, events, framer)
            if (begun != com.ditchoom.http.h1.Begun.Started) return abort(End.Lost(LossKind.Other))
        }
        val next = h1.onFlush(out, now)
        if (phase != P_HANDSHAKE) return next
        handshakeEnd?.let { return abort(refusedEnd(it)) }
        if (now.raw >= handshakeAt) return abort(End.Lost(LossKind.HandshakeUnanswered))
        return earliest(next, handshakeAt)
    }

    override fun onEnd(
        end: Failure,
        now: Nanos,
    ) {
        this.now = now
        h1.onEnd(end, now)
        finish(end)
    }

    override fun toString(): String = "WsCarrier(phase=$phase, rx=$rx, inbound=$inbound, output=$output)"

    // ── the upgrade ─────────────────────────────────────────────────────────────────────────────────────────────

    private val events =
        object : ResponseEvents<ReceivedResponse> {
            override fun head(response: ReceivedResponse) {
                val code = response.status.code
                if (code in 100..199 && code != 101) return
                if (code != 101) {
                    refusal = WsRefusal.Status(response.status, PeerReason.None, response.fields.retryAfter())
                    return
                }
                switched = true
                checkSwitch(response.fields, request, expectedAccept, { negotiated = it }, { refusal = WsRefusal.Invalid(it) })
            }

            override fun piece(content: ByteSegments) = content.close()

            override fun ended(
                end: End,
                trailers: Fields,
            ) {
                if (end === End.PeerFinished && switched) return
                handshakeEnd = end
            }
        }

    private var negotiated: Negotiated? = null
    private var switched = false

    private fun refusedEnd(httpEnd: Failure): Failure =
        when (val r = refusal) {
            null -> {
                when (httpEnd) {
                    is End.Lost, is End.Overrun -> httpEnd
                    is End.Violated, is End.Truncated -> End.Lost(WsLoss.HandshakeEnded)
                    else -> if (httpEnd is End) End.Lost(WsLoss.HandshakeEnded) else httpEnd
                }
            }

            else -> {
                r
            }
        }

    /** The machine the switched connection hands every later byte and call to. */
    private val framer =
        object : Machine {
            override fun onBytes(
                input: Inlet,
                mark: Mark,
                now: Nanos,
            ): Want = framedBytes(input, mark)

            override fun onFlush(
                out: Outlet,
                now: Nanos,
            ): Next = framedFlush(out)

            override fun onEnd(
                end: Failure,
                now: Nanos,
            ) = Unit
        }

    private fun open(): Boolean {
        refusal?.let {
            abort(it)
            return false
        }
        val n = negotiated ?: return false
        when (val d = n.deflate) {
            Deflating.Off -> {
                Unit
            }

            is Deflating.On -> {
                inflater = context(factory) { newInflater() }
                inboundTakeover = d.inbound
                when (val o = d.outbound) {
                    Outbound.Plain -> {
                        Unit
                    }

                    is Outbound.Deflated -> {
                        val level = (request.compression as PerMessageDeflate).level
                        deflater = context(factory) { newDeflater(level, o.windowBits) }
                        outboundTakeover = o.takeover
                        // Incompressible bytes grow under deflate: zlib's worst case is +0.1% plus a few bytes per block.
                        z = Growable(factory, INITIAL_BYTES, maxQueuedSendBytes + maxQueuedSendBytes / 512 + 1024)
                    }
                }
            }
        }
        up = Growable(factory, INITIAL_BYTES, maxQueuedSendBytes)
        phase = P_OPEN
        return true
    }

    // ── inbound ─────────────────────────────────────────────────────────────────────────────────────────────────

    private fun framedBytes(
        input: Inlet,
        mark: Mark,
    ): Want {
        val b = input.bytes
        // Frames can come in the same read as the 101: the connection opens on them, before any flush.
        if (phase == P_HANDSHAKE) open()
        if (phase != P_OPEN || inbound != IN_OPEN) {
            b.position(b.limit())
            return Want.More
        }
        if (aboveWants == A_HOLD) {
            if (mark == Mark.Finished && inbound == IN_OPEN) peerFinishedOutsideClose()
            return holdAnswer()
        }
        val want = readFrames(input, b)
        if (mark == Mark.Finished && inbound == IN_OPEN) peerFinishedOutsideClose()
        return want
    }

    private fun readFrames(
        input: Inlet,
        b: ReadBuffer,
    ): Want {
        while (true) {
            if (inbound != IN_OPEN) {
                b.position(b.limit())
                return Want.More
            }
            if (aboveWants == A_HOLD) return holdAnswer()
            if (rx == RX_HEADER) {
                val r = b.remaining()
                if (r == 0) return Want.More
                if (r < 2) return Want.atLeast(2.bytes)
                val p = b.position()
                val b0 = b[p].toInt() and 0xFF
                val b1 = b[p + 1].toInt() and 0xFF
                val len7 = b1 and 0x7F
                val headerSize =
                    2 + (
                        if (len7 == 126) {
                            2
                        } else if (len7 == 127) {
                            8
                        } else {
                            0
                        }
                    ) + (if (b1 and 0x80 != 0) 4 else 0)
                if (r < headerSize) return Want.atLeast(headerSize.bytes)
                val length =
                    when (len7) {
                        126 -> ((b[p + 2].toInt() and 0xFF) shl 8 or (b[p + 3].toInt() and 0xFF)).toLong()
                        127 -> b.getLong(p + 2)
                        else -> len7.toLong()
                    }
                val opcode = b0 and 0x0F
                val fin = b0 and 0x80 != 0
                val rsv1 = b0 and 0x40 != 0
                if (length < 0) return fail(1002, WsViolation.BadLength)
                if (b0 and 0x30 != 0) return fail(1002, WsViolation.ReservedBits)
                if (b1 and 0x80 != 0) return fail(1002, WsViolation.MaskedFrame)
                if (opcode >= 8) {
                    if (opcode > 10) return fail(1002, WsViolation.ReservedOpcode)
                    if (rsv1) return fail(1002, WsViolation.ReservedBits)
                    if (!fin || length > 125) return fail(1002, WsViolation.BadControlFrame)
                    val whole = headerSize + length.toInt()
                    if (r < whole) return Want.atLeast(whole.bytes)
                    val w = control(opcode, b, p + headerSize, length.toInt())
                    b.position(p + whole)
                    if (w != CONTINUE) return Want.More
                    continue
                }
                if (opcode in 3..7) return fail(1002, WsViolation.ReservedOpcode)
                if (opcode == 0) {
                    if (!msgOpen) return fail(1002, WsViolation.UnexpectedContinuation)
                    if (rsv1) return fail(1002, WsViolation.ReservedBits)
                } else {
                    if (msgOpen) return fail(1002, WsViolation.ExpectedContinuation)
                    if (rsv1 && inflater == null) return fail(1002, WsViolation.ReservedBits)
                    msgOpen = true
                    msgKind = WsKind.ofOpcode(opcode)
                    msgCompressed = rsv1
                    msgBytes = 0
                    utf8.reset()
                }
                if (!msgCompressed) {
                    msgBytes += length
                    if (msgBytes > maxMessageBytes) return overrun()
                }
                b.position(p + headerSize)
                frameOpcode = opcode
                frameFin = fin
                frameLength = length
                frameLeft = length
                frameDone = 0
                validated = 0
                rx = RX_PAYLOAD
                if (length == 0L && !(fin && !msgCompressed)) {
                    // An empty fragment that ends nothing has no bytes to hand up.
                    if (msgCompressed && fin) {
                        if (!inflateTail()) return Want.More
                        endFrame()
                        if (offerPending(true) != CONTINUE) return aboveAnswer()
                    } else {
                        endFrame()
                    }
                    continue
                }
            }
            // RX_PAYLOAD
            val w =
                if (msgCompressed) {
                    inflatePayload(b)
                } else if (pendingUnread() == 0) {
                    offerInPlace(input, b)
                } else {
                    copyPayload(b)
                }
            if (w == CONTINUE) continue
            return if (w == WAIT) Want.More else aboveAnswer()
        }
    }

    private fun aboveAnswer(): Want = if (aboveWants == A_HOLD) holdAnswer() else Want.More

    /** What the host is told while the machine above holds: [Want.Hold] for a wait the flush ends; a reader's pause is ended by the machine, so bytes just stay unread. */
    private fun holdAnswer(): Want = if (paused == Pause.Reader) Want.More else Want.Hold

    private fun pendingUnread(): Int = pending?.unread ?: 0

    /** A whole or partial uncompressed frame offered straight from the lent bytes. */
    private fun offerInPlace(
        input: Inlet,
        b: ReadBuffer,
    ): Int {
        val p = b.position()
        val before = frameLeft
        val n = minOf(frameLeft, b.remaining().toLong()).toInt()
        val eom = n.toLong() == frameLeft && frameFin
        if (n == 0 && !eom) return WAIT
        if (aboveWants == A_STOPPED) {
            b.position(p + n)
            frameLeft -= n
            frameDone += n
            if (frameLeft == 0L) endFrame()
            return CONTINUE
        }
        if (msgKind == WsKind.Text && checksText) {
            val from = p + (validated - frameDone).toInt()
            if (!utf8.check(b, from, p + n)) return failStep(1007, WsViolation.InvalidUtf8)
            validated = frameDone + n
            if (eom && !utf8.atBoundary) return failStep(1007, WsViolation.InvalidUtf8)
        }
        val limit = b.limit()
        b.setLimit(p + n)
        curKind = msgKind
        val want = above.onBytes(inPlace.on(input), if (eom) Mark.EndOfMessage else Mark.None, now)
        val consumed = b.position() - p
        b.setLimit(limit)
        noteWant(want)
        if (paused == Pause.Reader && consumed == 0) {
            // The machine took nothing and paused (its reader still holds the last piece). The bytes stay with the link, which
            // offers them again when the machine resumes; an empty message end has no bytes to leave, so the carrier offers it itself.
            if (n == 0) {
                endFrame()
                owed = OFFER_EMPTY_END
            }
            return STOP
        }
        frameDone += consumed
        frameLeft -= consumed
        if (frameLeft == 0L) {
            endFrame()
            return if (aboveWants == A_HOLD) STOP else CONTINUE
        }
        val unread = n - consumed
        if (n.toLong() < before) {
            // The frame's payload has not all arrived: leave the rest with the link, to be offered again with more.
            return if (aboveWants == A_HOLD) STOP else WAIT
        }
        // The whole rest of the frame is here and the machine left [unread] of it: it continues past this frame, so
        // those bytes move into the carrier's own (one copy, of what was left only).
        val pend = pendingFor(unread) ?: return overrunStep()
        val view = pend.writeView()
        b.setLimit(p + n)
        b.position(p + consumed)
        view.write(b)
        pend.wrote()
        b.setLimit(limit)
        frameDone += unread
        frameLeft -= unread
        endFrame()
        return if (aboveWants == A_HOLD) STOP else CONTINUE
    }

    /** Uncompressed payload appended to what the machine above left unread, then offered from the carrier's bytes. */
    private fun copyPayload(b: ReadBuffer): Int {
        val p = b.position()
        val n = minOf(frameLeft, b.remaining().toLong()).toInt()
        val eom = n.toLong() == frameLeft && frameFin
        if (n == 0 && !eom) return WAIT
        if (msgKind == WsKind.Text && checksText) {
            if (!utf8.check(b, p, p + n)) return failStep(1007, WsViolation.InvalidUtf8)
            if (eom && !utf8.atBoundary) return failStep(1007, WsViolation.InvalidUtf8)
        }
        val pend = pendingFor(n) ?: return overrunStep()
        val limit = b.limit()
        b.setLimit(p + n)
        val view = pend.writeView()
        view.write(b)
        pend.wrote()
        b.setLimit(limit)
        frameLeft -= n
        if (frameLeft == 0L) endFrame()
        return offerPending(eom)
    }

    private fun inflatePayload(b: ReadBuffer): Int {
        val p = b.position()
        val n = minOf(frameLeft, b.remaining().toLong()).toInt()
        if (n == 0) return WAIT
        val pend = pendingFor(0) ?: return overrunStep()
        val before = pend.writeAt
        val limit = b.limit()
        b.setLimit(p + n)
        val code = inflater!!.inflate(b, pend)
        b.setLimit(limit)
        b.position(p + n)
        frameLeft -= n
        if (code != WsInflater.INFLATED) return inflateFailed(code)
        val eom = frameLeft == 0L && frameFin
        if (eom && !inflateTail()) return STOP
        if (!checkInflated(before)) return STOP
        if (eom && msgKind == WsKind.Text && checksText && !utf8.atBoundary) return failStep(1007, WsViolation.InvalidUtf8)
        if (frameLeft == 0L) endFrame()
        return offerPending(eom)
    }

    /** Inflates the empty block a sender stripped (RFC 7692 §7.2.2); false when the message failed. */
    private fun inflateTail(): Boolean {
        val pend = pendingFor(0) ?: return overrunStep() == CONTINUE
        val before = pend.writeAt
        val tail = tail ?: tailOf(factory).also { tail = it }
        tail.position(0)
        val code = inflater!!.inflate(tail, pend)
        if (code != WsInflater.INFLATED) return inflateFailed(code) == CONTINUE
        if (inboundTakeover == Takeover.Reset) inflater!!.reset()
        return checkInflated(before)
    }

    private fun checkInflated(before: Int): Boolean {
        val pend = pending!!
        msgBytes += pend.writeAt - before
        if (msgBytes > maxMessageBytes) return overrunStep() == CONTINUE
        if (msgKind == WsKind.Text &&
            checksText &&
            !utf8.check(pend.buffer, before, pend.writeAt)
        ) {
            return failStep(1007, WsViolation.InvalidUtf8) == CONTINUE
        }
        return true
    }

    private fun inflateFailed(code: Int): Int = if (code == WsInflater.TOO_BIG) overrunStep() else failStep(1007, WsViolation.InflateFailed)

    /** Offers the carrier's unread bytes to the machine above, ending at the message's end when [eom]. */
    private fun offerPending(eom: Boolean): Int {
        val pend = pending ?: return CONTINUE
        if (aboveWants == A_STOPPED) {
            pend.clear()
            return CONTINUE
        }
        if (pend.unread == 0 && !eom) return CONTINUE
        curKind = msgKind
        pend.readView()
        val want = above.onBytes(fromPending, if (eom) Mark.EndOfMessage else Mark.None, now)
        pend.read()
        noteWant(want)
        // What the machine waits on is not at the link: the carrier's own bytes are offered again by the flush that ends the wait.
        if (paused == Pause.Reader) owed = if (eom) OFFER_PENDING_END else OFFER_PENDING
        return if (aboveWants == A_HOLD) STOP else CONTINUE
    }

    /** What the machine above asked to wait on, offered again now that its wait is over: only what is not at the link. */
    private fun reofferOwed() {
        val what = owed
        owed = OFFER_NOTHING
        when (what) {
            OFFER_PENDING -> {
                offerPending(false)
            }

            OFFER_PENDING_END -> {
                offerPending(true)
            }

            OFFER_EMPTY_END -> {
                curKind = msgKind
                noteWant(above.onBytes(NoBytes, Mark.EndOfMessage, now))
                if (paused == Pause.Reader) owed = OFFER_EMPTY_END
            }
        }
    }

    private fun noteWant(want: Want) {
        want.fold({}, {}, { if (aboveWants == A_MORE) aboveWants = A_HOLD }, { aboveWants = A_STOPPED })
    }

    private fun endFrame() {
        rx = RX_HEADER
        if (frameFin) {
            msgOpen = false
            if (msgKind == WsKind.Text) utf8.reset()
        }
    }

    private fun pendingFor(bytes: Int): Growable? {
        val pend = pending ?: Growable(factory, INITIAL_BYTES, maxMessageBytes).also { pending = it }
        return if (pend.ensure(maxOf(bytes, 1))) pend else null
    }

    /** A control frame whose payload is `[at, at + length)` of [b]. */
    private fun control(
        opcode: Int,
        b: ReadBuffer,
        at: Int,
        length: Int,
    ): Int {
        when (opcode) {
            OP_PING -> {
                if (output != OUT_OPEN) return CONTINUE
                if (pongCount == PONG_SLOTS) {
                    pongHead = (pongHead + 1) % PONG_SLOTS
                    pongCount--
                }
                val slot = (pongHead + pongCount) % PONG_SLOTS
                for (i in 0 until length) pongs[slot * MAX_CONTROL + i] = b[at + i]
                pongLengths[slot] = length
                pongCount++
            }

            OP_PONG -> {
                pingAt = NEVER
            }

            else -> {
                if (length == 1) return failStep(1002, WsViolation.BadClose)
                var reason: PeerReason = PeerReason.None
                if (length >= 2) {
                    val code = (b[at].toInt() and 0xFF) shl 8 or (b[at + 1].toInt() and 0xFF)
                    if (!isCloseFrameCode(code)) return failStep(1002, WsViolation.BadClose)
                    reasonUtf8.reset()
                    if (!reasonUtf8.check(b, at + 2, at + length) || !reasonUtf8.atBoundary) {
                        return failStep(1007, WsViolation.InvalidUtf8)
                    }
                    if (length > 2) {
                        val text = factory.allocate((length - 2).bytes)
                        try {
                            for (i in 2 until length) text.writeByte(b[at + i])
                            text.resetForRead()
                            reason = peerReasonOf(text)
                        } finally {
                            text.freeNativeMemory()
                        }
                    }
                    peerCode = code
                } else {
                    peerCode = 1005
                }
                peerReason = reason
                inbound = IN_CLOSED
                if (output == OUT_OPEN) {
                    output = OWED or BY_PEER
                    if (peerCode == 1005) {
                        closeBodyLength = 0
                    } else {
                        closeBody.resetForWrite()
                        closeBody.writeShort(peerCode.toShort())
                        closeBodyLength = 2
                    }
                }
                if (aboveWants != A_STOPPED) {
                    above.onBytes(NoBytes, Mark.Finished, now).fold({}, {}, {}, {})
                    aboveWants = A_STOPPED
                }
                return STOP
            }
        }
        return CONTINUE
    }

    /** The peer broke a rule: close with [code], then the link ends with the violation. */
    private fun fail(
        code: Int,
        violation: WsViolation,
    ): Want {
        failStep(code, violation)
        return Want.More
    }

    private fun failStep(
        code: Int,
        violation: WsViolation,
    ): Int {
        if (verdict == null) verdict = violation
        closeOnError(code)
        return STOP
    }

    private fun overrun(): Want {
        overrunStep()
        return Want.More
    }

    private fun overrunStep(): Int {
        if (verdict == null) verdict = End.Overrun(Limit.MessageBytes, maxMessageBytes)
        closeOnError(1009)
        return STOP
    }

    private fun closeOnError(code: Int) {
        inbound = IN_FAILED
        if (output == OUT_OPEN) {
            output = OWED or BY_FAILURE
            closeBody.resetForWrite()
            closeBody.writeShort(code.toShort())
            closeBodyLength = 2
        }
    }

    /** The link finished without a close frame. */
    private fun peerFinishedOutsideClose() {
        if (inbound != IN_OPEN) return
        inbound = IN_GONE
        if (verdict == null && rx == RX_PAYLOAD) {
            verdict = End.Truncated(WsFrames.Data, frameLength, frameLength - frameLeft)
        }
    }

    // ── outbound ────────────────────────────────────────────────────────────────────────────────────────────────

    private fun framedFlush(out: Outlet): Next {
        if (phase == P_HANDSHAKE && !open()) return Next.abort(ABORT)
        if (abortOwed) return Next.abort(ABORT)
        if (stage(output) == FINISHED) return deadlines(Next.Idle)
        val room = out.buffer()
        if (!drain(room)) return deadlines(Next.Idle)
        if (!writeControls(room)) return deadlines(Next.Idle)
        var next = Next.Idle
        if (output == OUT_OPEN && verdict == null) {
            if (aboveWants == A_HOLD && paused == Pause.No) aboveWants = A_MORE
            next = above.onFlush(aboveOutlet, now)
            if (paused == Pause.No && owed != OFFER_NOTHING) reofferOwed()
            sealOpen(endOfFlush = true)
            var aborted = false
            next.fold({}, {}, {}, { _ ->
                aborted = true
                if (verdict == null) verdict = End.WeReset(WsCloseCode.InternalError)
            })
            if (aborted) return abort()
            if (!drain(room)) return deadlines(next)
            if (!writeControls(room)) return deadlines(next)
        }
        // Done when both closes crossed, when we fail the connection (RFC 6455 §7.1.7), or when the peer left without one.
        if ((stage(output) == SENT && (inbound == IN_CLOSED || by(output) == BY_FAILURE)) || inbound == IN_GONE) {
            output = FINISHED or by(output)
            out.cut(Mark.Finished)
        }
        return deadlines(next)
    }

    private fun deadlines(next: Next): Next {
        if (abortOwed) return Next.abort(ABORT)
        if (now.raw >= pingAt) {
            if (verdict == null) verdict = End.Lost(LossKind.KeepAliveUnanswered)
            return abort()
        }
        if (now.raw >= closeAt) {
            if (verdict == null && inbound != IN_CLOSED) verdict = End.Lost(WsLoss.CloseTimedOut)
            return abort()
        }
        return earliest(earliest(next, pingAt), closeAt)
    }

    private fun abort(): Next {
        abortOwed = true
        return Next.abort(ABORT)
    }

    private fun abort(end: Failure): Next {
        if (verdict == null) verdict = end
        return abort()
    }

    private val aboveOutlet =
        object : Outlet {
            override fun buffer(): WriteBuffer {
                sync()
                lent = true
                return up!!.writeView()
            }

            override fun cut(mark: Mark) {
                sync()
                if (mark == Mark.Finished) {
                    sealOpen(endOfFlush = true)
                    if (output == OUT_OPEN) {
                        output = OWED or BY_US
                        if (closeBodyLength == 0) {
                            closeBody.resetForWrite()
                            closeBody.writeShort(closeCode.toShort())
                            closeBodyLength = 2
                        }
                    }
                    return
                }
                seal(fin = mark == Mark.EndOfMessage || request.boundary == WsBoundary.EachFlush, explicit = mark == Mark.EndOfMessage)
            }

            override fun link(
                body: ByteSegments,
                mark: Mark,
            ): Put {
                sync()
                val u = up!!
                val size = body.size.inWholeBytes.toInt()
                if (framesCount >= FRAME_SLOTS - 1 || !u.ensure(size)) return Put.Full
                val view = u.writeView()
                body.forEachRunInPlace { view.write(it) }
                body.close()
                u.wrote()
                cut(mark)
                return Put.Taken
            }
        }

    private fun sync() {
        if (lent) {
            lent = false
            up!!.wrote()
        }
    }

    /** At the end of the machine's flush: what it wrote without a cut. */
    private fun sealOpen(endOfFlush: Boolean) {
        sync()
        val u = up ?: return
        if (u.writeAt == unsealedAt) return
        seal(fin = endOfFlush && request.boundary == WsBoundary.EachFlush, explicit = false)
    }

    /** Frames the bytes written since the last seal: the end of a message when [fin]. */
    private fun seal(
        fin: Boolean,
        explicit: Boolean,
    ) {
        val u = up!!
        val start = unsealedAt
        val end = u.writeAt
        if (end == start && !msgOutOpen && !explicit) return
        val opcode = if (msgOutOpen) 0 else sendKind.opcode
        val d = deflater
        val head: Int
        val frameEnd: Int
        if (d != null) {
            val zz = z!!
            val src = u.buffer
            src.setLimit(end)
            src.position(start)
            val zBefore = zz.writeAt
            if (!d.deflate(src, zz, flush = fin)) {
                abortOwed = true
                if (verdict == null) verdict = End.Overrun(Limit.QueuedSendBytes, maxQueuedSendBytes)
                return
            }
            if (fin) {
                stripTail(zz, zBefore)
                if (outboundTakeover == Takeover.Reset) d.reset()
            }
            u.readAt = end
            head = (if (fin) 0x80 else 0) or (if (!msgOutOpen) 0x40 else 0) or opcode
            frameEnd = zz.writeAt
        } else {
            head = (if (fin) 0x80 else 0) or opcode
            frameEnd = end
        }
        pushFrame(frameEnd, head)
        unsealedAt = end
        msgOutOpen = !fin
        if (!msgOutOpen) msgStartInZ = z?.writeAt ?: 0
    }

    private var msgStartInZ = 0

    /** Drops the sync flush's `00 00 FF FF` (RFC 7692 §7.2.1); an empty result is one `00` (§7.2.3.6). */
    private fun stripTail(
        zz: Growable,
        flushedFrom: Int,
    ) {
        if (zz.writeAt - flushedFrom >= TAIL_LENGTH && isTail(zz.buffer, zz.writeAt - TAIL_LENGTH)) zz.writeAt -= TAIL_LENGTH
        if (zz.writeAt == msgStartInZ) {
            zz.ensure(1)
            zz.buffer[zz.writeAt] = 0
            zz.writeAt++
        }
    }

    private fun pushFrame(
        end: Int,
        head: Int,
    ) {
        val slot = (framesHead + framesCount) % FRAME_SLOTS
        frameEnds[slot] = end
        frameHeads[slot] = head
        framesCount++
    }

    /** Writes queued frames into [room], masked; false when room ran out first. */
    private fun drain(room: WriteBuffer): Boolean {
        val source = z ?: up ?: return true
        while (framesCount > 0) {
            val end = frameEnds[framesHead]
            val length = end - txAt
            if (!txHeaderDone) {
                val headerSize = headerSize(length.toLong())
                if (room.remaining() < headerSize + (if (length > 0) 1 else 0)) return false
                txMask = random.nextInt()
                writeHeader(room, frameHeads[framesHead], length.toLong(), txMask)
                txHeaderDone = true
                txSent = 0
            }
            val n = minOf(room.remaining(), length - txSent)
            if (n > 0) {
                val src = source.buffer
                src.setLimit(txAt + txSent + n)
                src.position(txAt + txSent)
                maskInto(room, src, txMask, txSent and 3)
                txSent += n
            }
            if (txSent < length) return false
            txAt = end
            txHeaderDone = false
            framesHead = (framesHead + 1) % FRAME_SLOTS
            framesCount--
        }
        // Everything sealed is on the wire: reclaim the bytes unless the machine is mid-write.
        val u = up!!
        if (z != null) {
            z!!.clear()
            txAt = 0
            msgStartInZ = 0
            if (u.writeAt == unsealedAt) {
                u.clear()
                unsealedAt = 0
            }
        } else if (u.writeAt == unsealedAt) {
            u.clear()
            unsealedAt = 0
            txAt = 0
        }
        return true
    }

    /** Close, pongs and a probe's ping, each whole or not at all; false when room ran out first. */
    private fun writeControls(room: WriteBuffer): Boolean {
        if (stage(output) == OWED) {
            if (room.remaining() < 6 + closeBodyLength) return false
            closeBody.position(0)
            closeBody.setLimit(closeBodyLength)
            writeControl(room, OP_CLOSE, closeBody)
            output = SENT or by(output)
            closeAt = deadline(now.raw, request.closeWithin)
            pongCount = 0
            pingOwed = false
            pingAt = NEVER
            return true
        }
        if (output != OUT_OPEN) return true
        while (pongCount > 0) {
            val length = pongLengths[pongHead]
            if (room.remaining() < 6 + length) return false
            pongs.setLimit(pongHead * MAX_CONTROL + length)
            pongs.position(pongHead * MAX_CONTROL)
            writeControl(room, OP_PONG, pongs)
            pongs.setLimit(pongs.capacity)
            pongHead = (pongHead + 1) % PONG_SLOTS
            pongCount--
        }
        if (pingOwed) {
            if (room.remaining() < 6) return false
            pingOwed = false
            writeControl(room, OP_PING, ReadBuffer.EMPTY_BUFFER)
        }
        return true
    }

    private fun writeControl(
        room: WriteBuffer,
        opcode: Int,
        payload: ReadBuffer,
    ) {
        val mask = random.nextInt()
        writeHeader(room, 0x80 or opcode, payload.remaining().toLong(), mask)
        maskInto(room, payload, mask, 0)
    }

    // ── the end ─────────────────────────────────────────────────────────────────────────────────────────────────

    private fun finish(linkEnd: Failure) {
        if (delivered) return
        delivered = true
        val end = verdict ?: endFor(linkEnd)
        inflater?.close()
        deflater?.close()
        pending?.close()
        up?.close()
        z?.close()
        keptPool.close()
        tail?.freeNativeMemory()
        tail = null
        headMemory.freeAll()
        closeBody.freeNativeMemory()
        pongs.freeNativeMemory()
        above.onEnd(end, now)
    }

    private fun endFor(linkEnd: Failure): Failure {
        if (phase != P_OPEN) return refusedEnd(handshakeEnd ?: linkEnd)
        val sent = stage(output) == SENT || stage(output) == FINISHED
        if (inbound == IN_CLOSED && by(output) != BY_US) return peerEnd()
        if (sent && by(output) == BY_US) return End.WeClosed(codes.decode(closeCode.toLong()))
        if (inbound == IN_CLOSED) return peerEnd()
        return when (linkEnd) {
            is End.Lost, is End.Overrun -> {
                linkEnd
            }

            End.WeFinished -> {
                End.WeFinished
            }

            is End.WeClosed, is End.WeReset -> {
                End.WeReset(WsCloseCode.Abnormal)
            }

            is End.ByPeer -> {
                if (rx == RX_PAYLOAD) {
                    End.Truncated(WsFrames.Data, frameLength, frameLength - frameLeft)
                } else {
                    End.PeerReset(WsCloseCode.Abnormal)
                }
            }

            is End.Violated, is End.Truncated -> {
                End.Lost(WsLoss.HandshakeEnded)
            }

            else -> {
                linkEnd
            }
        }
    }

    private fun peerEnd(): End = End.PeerClosed(codes.decode(peerCode.toLong()), peerReason)

    // ── inlets lent to the machine above ────────────────────────────────────────────────────────────────────────

    /** The lent bytes themselves, narrowed to a frame's payload; a keep keeps the link's own slice. */
    private val inPlace = InPlace()

    private class InPlace : Inlet {
        private var lower: Inlet = NoBytes

        fun on(lower: Inlet): InPlace {
            this.lower = lower
            return this
        }

        override val bytes: ReadBuffer get() = lower.bytes

        override fun keep(length: Int): ByteSegments = lower.keep(length)

        override fun keep(
            length: Int,
            credit: Credit,
        ): ByteSegments = lower.keep(length, credit)
    }

    /** The carrier's own unread bytes; a keep copies into a recycled buffer. */
    private val fromPending =
        object : Inlet {
            override val bytes: ReadBuffer get() = pending!!.buffer

            override fun keep(length: Int): ByteSegments {
                val b = pending!!.buffer
                val at = b.position()
                if (length < 0 || length > b.remaining()) throw KeptPastOffered(length, b.remaining())
                val kept = keptPool.copyOf(b, at, length)
                b.position(at + length)
                return kept
            }

            // A copy kept with a credit hands its length back on the link's wake when released.
            override fun keep(
                length: Int,
                credit: Credit,
            ): ByteSegments {
                val b = pending!!.buffer
                val at = b.position()
                if (length < 0 || length > b.remaining()) throw KeptPastOffered(length, b.remaining())
                val kept = keptPool.copyOf(b, at, length, credit)
                b.position(at + length)
                return kept
            }
        }

    private companion object {
        const val P_START = 0
        const val P_HANDSHAKE = 1
        const val P_OPEN = 2

        // How input stands: read; or discarded after the peer's close, our failure, or the link finishing without one.
        const val IN_OPEN = 0
        const val IN_CLOSED = 1
        const val IN_FAILED = 2
        const val IN_GONE = 3

        // Our close frame, as one value: OUT_OPEN, or a stage (owed, on the wire, our side finished) with who began it.
        const val OUT_OPEN = 0
        const val OWED = 1
        const val SENT = 2
        const val FINISHED = 3
        const val BY_US = 4
        const val BY_PEER = 8
        const val BY_FAILURE = 12

        fun stage(output: Int): Int = output and 3

        fun by(output: Int): Int = output and 12

        // What the machine above last answered: more bytes, hold until its next flush, or no more input.
        const val A_MORE = 0
        const val A_HOLD = 1
        const val A_STOPPED = 2

        const val OFFER_NOTHING = 0
        const val OFFER_PENDING = 1
        const val OFFER_PENDING_END = 2
        const val OFFER_EMPTY_END = 3

        const val RX_HEADER = 0
        const val RX_PAYLOAD = 1

        // Steps inside one onBytes: go on parsing, wait for more bytes, or stop for this call.
        const val CONTINUE = 0
        const val WAIT = 1
        const val STOP = 2

        const val OP_CLOSE = 8
        const val OP_PING = 9
        const val OP_PONG = 10

        const val MAX_CONTROL = 125
        const val PONG_SLOTS = 16
        const val FRAME_SLOTS = 64
        const val INITIAL_BYTES = 16 * 1024
        const val NEVER = Long.MAX_VALUE
        val ABORT: EndCode = EndCode.None

        /** `00 00 FF FF`, made in [memory] and given back when the carrier ends. */
        fun tailOf(memory: BufferFactory): PlatformBuffer =
            memory.allocate(TAIL_LENGTH.bytes).also {
                it.writeByte(0)
                it.writeByte(0)
                it.writeByte(-1)
                it.writeByte(-1)
                it.resetForRead()
            }
    }
}

/** No bytes: what a delivery that is only a mark lends. */
private enum class Pause { No, Reader }

private object NoBytes : Inlet {
    override val bytes: ReadBuffer get() = ReadBuffer.EMPTY_BUFFER

    override fun keep(length: Int): ByteSegments = throw KeptPastOffered(length, 0)

    override fun keep(
        length: Int,
        credit: Credit,
    ): ByteSegments = throw KeptPastOffered(length, 0)
}

/** A machine kept [length] bytes of an offer that had [unread]. A bug in that machine. */
public class KeptPastOffered(
    public val length: Int,
    public val unread: Int,
) : IllegalStateException() {
    override fun toString(): String = "KeptPastOffered(length=$length, unread=$unread)"
}

/**
 * The clock reading [within] after [now], held at [Long.MAX_VALUE] ("never", as [earliest] reads it) instead of wrapping
 * negative: an unbounded wait ([kotlin.time.Duration.INFINITE], or any wait past the clock's range) never falls due.
 */
internal fun deadline(
    now: Long,
    within: kotlin.time.Duration,
): Long {
    val wait = within.inWholeNanoseconds
    return if (wait > Long.MAX_VALUE - now) Long.MAX_VALUE else now + wait
}

/** As [next], and no later than [at] ([Long.MAX_VALUE]: never). */
internal fun earliest(
    next: Next,
    at: Long,
): Next {
    if (at == Long.MAX_VALUE) return next
    return next.fold({ Next.wakeAt(Nanos(at)) }, { Next.wakeAt(Nanos(minOf(it.raw, at))) }, { next }, { next })
}

/** Bytes of a client frame header for [length]: 2, +2 or +8 for the length, +4 for the mask. */
internal fun headerSize(length: Long): Int =
    6 + (
        if (length > 65535) {
            8
        } else if (length > 125) {
            2
        } else {
            0
        }
    )

internal fun writeHeader(
    out: WriteBuffer,
    head: Int,
    length: Long,
    mask: Int,
) {
    out.writeByte(head.toByte())
    when {
        length <= 125 -> {
            out.writeByte((0x80 or length.toInt()).toByte())
        }

        length <= 65535 -> {
            out.writeByte((0x80 or 126).toByte())
            out.writeByte((length shr 8).toByte())
            out.writeByte(length.toByte())
        }

        else -> {
            out.writeByte((0x80 or 127).toByte())
            for (shift in 56 downTo 0 step 8) out.writeByte((length shr shift).toByte())
        }
    }
    out.writeByte((mask ushr 24).toByte())
    out.writeByte((mask ushr 16).toByte())
    out.writeByte((mask ushr 8).toByte())
    out.writeByte(mask.toByte())
}

/**
 * Copies [source]'s remaining bytes into [out], XORed with [mask] from byte [offset] of it (RFC 6455 §5.3), 8 bytes at a
 * time. Done here rather than with buffer's `xorMaskCopy`, whose JVM version duplicates both ByteBuffers per call: free
 * under C2's escape analysis, 112 B a frame under C1.
 */
internal fun maskInto(
    out: WriteBuffer,
    source: ReadBuffer,
    mask: Int,
    offset: Int,
) {
    val n = source.remaining()
    val at = source.position()
    var i = 0
    if (out.byteOrder == source.byteOrder) {
        val shift = (offset and 3) * 8
        val m = if (shift == 0) mask else (mask shl shift) or (mask ushr (32 - shift))
        val big = (m.toLong() shl 32) or (m.toLong() and 0xFFFF_FFFFL)
        // The mask's bytes in the order a little-endian long holds them.
        val long = if (source.byteOrder == ByteOrder.BIG_ENDIAN) big else reverseBytes(big)
        while (i + 8 <= n) {
            out.writeLong(source.getLong(at + i) xor long)
            i += 8
        }
    }
    while (i < n) {
        val m = (mask ushr (24 - 8 * ((offset + i) and 3))).toByte()
        out.writeByte((source[at + i].toInt() xor m.toInt()).toByte())
        i++
    }
    source.position(at + n)
}

private fun reverseBytes(v: Long): Long {
    var r = 0L
    for (k in 0 until 8) r = (r shl 8) or ((v ushr (8 * k)) and 0xFF)
    return r
}
