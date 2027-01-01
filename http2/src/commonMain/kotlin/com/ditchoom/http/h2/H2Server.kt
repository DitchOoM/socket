@file:OptIn(com.ditchoom.buffer.InternalBufferApi::class, InternalHttpApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.http.h2

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.http.BodyBound
import com.ditchoom.http.ContentLengthMismatch
import com.ditchoom.http.ContentOutlet
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.HttpWatch
import com.ditchoom.http.InternalHttpApi
import com.ditchoom.http.MessageContent
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.h2.H2Link.Companion.STEP_FAILED
import com.ditchoom.http.h2.H2Link.Companion.STEP_ON
import com.ditchoom.http.h2.H2Wire.MAX_WINDOW
import com.ditchoom.http.h2.H2Wire.PRIORITY
import com.ditchoom.http.h2.H2Wire.PUSH_PROMISE
import com.ditchoom.http.h2.H2Wire.RST_STREAM
import com.ditchoom.http.server.HttpServerOptions
import com.ditchoom.http.server.ServerWaits
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.CloseAsker
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.Inlet
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Next
import com.ditchoom.sansio.Outlet
import com.ditchoom.sansio.Probe
import com.ditchoom.sansio.Put
import com.ditchoom.sansio.Want
import kotlin.time.Duration

/**
 * The server role of one HTTP/2 connection (RFC 9113), a sans-io [Machine] over one ordered byte stream: TLS with ALPN `h2`, or
 * cleartext with prior knowledge (§3.3). The connection rules (framing, the preface, SETTINGS, PING, GOAWAY, HPACK, the connection
 * window) are the [H2Link]'s, shared with [H2Client]; this class is the server's stream rules: the stream states of §5.1, the
 * request rules of §8.1 to §8.5 ([HpackDecoder] with [HpackDecoder.REQUEST]), and the flow control of requests and responses (§5.2, §6.9).
 * Its commands run on the lane; they only record what is owed, and [onFlush] writes it.
 *
 * - A well-formed request goes to [H2Requests.request], which answers where its content and its end go ([com.ditchoom.http.RequestEvents]);
 *   a malformed one is reset with PROTOCOL_ERROR (§8.1.1) and no handler is called. Content comes as kept pieces, copied only when a
 *   handler that does not read leaves the link short of memory, and its credit goes back to the peer when the holder releases the piece.
 * - [respond] gives the response (HEADERS, then the content as DATA as the peer's windows and the link's room allow, then its
 *   trailers); [interim] an informational head first; [reset] ends the stream with RST_STREAM instead of an answer.
 * - The server never pushes (RFC 9113 §8.4): no PUSH_PROMISE is sent, a client's SETTINGS_ENABLE_PUSH of 0 or 1 is accepted and
 *   ignored, and a client's PUSH_PROMISE is a connection error.
 * - [close] says goodbye in two GOAWAY frames (§6.8): the first with no limit, the second, one round trip later, with the id of the
 *   last stream taken, so a request the client sent meanwhile is not lost; streams above it are ignored for the client to retry.
 * - A connection error (§5.4.1) sends GOAWAY with its code and ends every exchange with the [H2Violation]; a stream error
 *   (§5.4.2) resets that stream only.
 *
 * Steady state allocates nothing: requests decoded into an arena the connection owns, responses encoded through a buffer it owns,
 * content passed by reference.
 */
@ExperimentalHttpApi
public class H2Server(
    internal val settings: H2ServerSettings,
    /**
     * What every version's server is told. The machine keeps [ServerWaits.head] for a frame that has begun and for a header block, [ServerWaits.write] for a
     * client that opens no window or takes nothing, and the limits. [ServerWaits.idle], [ServerWaits.content] and the bytes a link holds are for whoever
     * runs it: the servers of `:http` keep them.
     */
    options: HttpServerOptions,
    /** Where the connection's own buffers come from: its HPACK tables and arenas, its header block, a GOAWAY's text. */
    internal val factory: BufferFactory,
    /** Whether this connection tells facts ([Http2]), and as which link. As [H2Client]: the default tells nothing. */
    internal val watch: HttpWatch = HttpWatch.Off,
    internal val requests: H2Requests,
) : Machine,
    Probe {
    internal val protocol = settings.protocol(options.limits)
    internal val rules =
        object : H2Streams {
            // A stream the client has not opened yet; even ids are the server's, and it opens none.
            override fun isIdle(stream: Int): Boolean = stream > highest || stream and 1 == 0

            override fun headersStart(stream: Int): Int = startHeaders(stream)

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

            // A client's GOAWAY speaks of the streams the server opens: it opens none.
            override fun goAwayCut(last: Int): Int = 0

            override fun collectCredit() = this@H2Server.collectCredit()

            override fun writeControl(out: Outlet): Boolean = writeStreamControl(out)

            override fun writeStreams(out: Outlet) = this@H2Server.writeStreams(out)

            override fun active(): Int = active

            override fun endAll(end: End) = this@H2Server.endAll(end)

            override fun owedRefusals(): Int = maxOf(owedCount, owedLargeCount)

            override fun lastStreamId(): Int = lastHandled
        }

    internal val link =
        H2Link(
            H2Role.Server,
            protocol,
            factory,
            watch,
            rules,
            settings.extendedConnect,
            settings.goodbyeGap,
            settings.abuse,
            options.waits.head.toDuration(),
            options.waits.write.toDuration(),
        )
    internal val view = ServerRequestView(link.decoder)
    internal val heads = ServerHeads(link.encoder)

    internal val slots = Array(protocol.maxConcurrentStreams) { ServerSlot() }
    internal var active = 0

    // The highest stream id the client opened, a refused one included (§5.1.1); the highest handed to a handler (a GOAWAY's last id).
    internal var highest = 0
    internal var lastHandled = 0
    internal var turn = 0

    internal val heldFlows = ArrayList<UploadFlow>()
    internal val spareFlows = ArrayList<UploadFlow>()

    // How often the lane offered bytes: what came in an earlier offer its handler has had time for ([Flow.grows]).
    internal var offers = 0

    // The DATA frame being read: the stream its octets go to, [NoServerSlot] when they are dropped.
    internal var dataSlot: ServerSlot = NoServerSlot

    // Streams this side reset or refused, newest last, bounded: a frame in flight on one is ignored, not a connection error (§5.1).
    // As many as the table has places: a client has no more streams than that until it reads a reset, so within one round trip none of
    // them falls out while its last frames are on the way.
    internal val weReset = IntArray(maxOf(WE_RESET, slots.size))
    internal var weResetAt = 0

    // RST_STREAMs owed for streams that never had a slot (refused, malformed), written by the next flush; bounded.
    internal val owedIds = IntArray(OWED_RESETS)
    internal val owedCodes = Array<H2Code>(OWED_RESETS) { H2Code.NoError }
    internal var owedCount = 0

    // 431 responses owed for requests whose head passed the list size, decoded and dropped (RFC 9113 §10.5.1): the stream id, negated
    // when the request is still being sent (the response is then followed by RST_STREAM(NO_ERROR), §8.1); bounded as the resets.
    internal val owedLarge = IntArray(OWED_RESETS)
    internal var owedLargeCount = 0

    // ── writing content ──────────────────────────────────────────────────────────────────────────────────────────
    internal var out: Outlet = NoOutlet
    internal var writing: ServerSlot = NoServerSlot
    internal val contentOutlet =
        object : ContentOutlet {
            override fun piece(piece: ByteSegments): Put = offerPiece(piece)

            override fun finish(trailers: Fields): Put = offerFinish(trailers)
        }

    /**
     * The final response to [stream]: [head] (a status of 200 to 599), then [content], pulled as the peer's windows and the link's room
     * allow, ending with its trailers. A response to HEAD, or with a status that forbids content (204, 304), has none whatever [content]
     * offers. [H2Answer.StreamGone] when the stream is over or already answered.
     *
     * @throws ConnectionSpecificField when [head] has a field HTTP/2 does not carry.
     * @throws ContentLengthMismatch when [head] declares content and [content] is [MessageContent.None].
     */
    public fun respond(
        stream: H2Stream,
        head: ResponseHead,
        content: MessageContent,
    ): H2Answer {
        if (head.status.code < 200) return H2Answer.WrongStatus
        if (!taking()) return H2Answer.Closed
        val slot = find(stream.id)
        if (slot === NoServerSlot || slot.reset == Owed.Yes || slot.answered == Owed.Yes) return H2Answer.StreamGone
        val declared = checkRequest(head.fields)
        val none = slot.noContent == Owed.Yes || head.status.forbidsContent
        if (!none && content === MessageContent.None && declared.declaresContent) throw declared.mismatch(0)
        slot.head = head
        slot.content = if (none) MessageContent.None else content
        slot.declared = if (none) BodyBound.None else declared
        slot.offered = 0
        slot.answered = Owed.Yes
        return H2Answer.Taken
    }

    /** An informational head (100 to 199 but 101: RFC 9113 §8.1, §8.6) before the final response. */
    public fun interim(
        stream: H2Stream,
        head: ResponseHead,
    ): H2Answer {
        val code = head.status.code
        if (code >= 200 || code == 101) return H2Answer.WrongStatus
        if (!taking()) return H2Answer.Closed
        val slot = find(stream.id)
        if (slot === NoServerSlot || slot.reset == Owed.Yes || slot.answered == Owed.Yes) return H2Answer.StreamGone
        if (slot.interimOwed == Owed.Yes) return H2Answer.Busy
        checkRequest(head.fields)
        slot.interim = head
        slot.interimOwed = Owed.Yes
        return H2Answer.Taken
    }

    /**
     * Ends [stream] with RST_STREAM([code]) (RFC 9113 §6.4): both directions end, a response not yet sent is dropped, and the exchange's
     * events end with `End.WeReset(code)`. [H2Code.RefusedStream] tells the client the request was never processed. No-op for a stream
     * that is already over.
     */
    public fun reset(
        stream: H2Stream,
        code: H2Code,
    ) {
        val slot = find(stream.id)
        if (slot === NoServerSlot || slot.reset == Owed.Yes) return
        resetStream(slot, code, End.WeReset(code))
    }

    /**
     * The call layer's handler of [stream] threw [cause]: the stream ends with RST_STREAM(INTERNAL_ERROR) (RFC 9113 §5.4.2), and the observer is told
     * the throw as the end of that reset. No-op for a stream that is already over.
     */
    public fun handlerThrew(
        stream: H2Stream,
        cause: Throwable,
    ) {
        val slot = find(stream.id)
        if (slot === NoServerSlot || slot.reset == Owed.Yes) return
        resetStream(slot, H2Code.InternalError, End.Threw(cause))
    }

    /**
     * The call layer's handler of [stream] has returned (or the exchange needs it no more). With [ResetAccounting.UntilHandlerReturns],
     * the place a stream holds in the table is free once the stream is over and this was told: a peer that resets streams as fast as it
     * opens them (CVE-2023-44487) never has more handlers running than the table has places. Tell it once for every request the
     * [H2Requests] was given, however the stream ended; telling it for a stream that is gone is a no-op.
     */
    public fun handlerReturned(stream: H2Stream) {
        if (stream.id == 0) return
        for (slot in slots) {
            if (slot.id != stream.id) continue
            slot.handler = Handler.Returned
            if (slot.retired == Owed.Yes) vacate(slot)
            return
        }
    }

    /**
     * Closes the connection in order, in two GOAWAY frames (§6.8): the first now, with no limit, so requests already on their way are
     * taken; the second one round trip later (or after [GoodbyeGap.Fixed]), with the id of the last stream taken. The streams in flight
     * run to their end, then the link is finished.
     */
    public fun close(by: CloseAsker = CloseAsker.App): Unit = link.close(by)

    /**
     * How the connection ended, given [link], the end its link reported: a failure this side recorded (a violation, a bound passed, a
     * deadline) when there was one; the client's GOAWAY when it sent one; else [link] itself.
     */
    public fun verdict(link: Failure): Failure = this.link.verdict(link)

    /** Records a PING as owed; [onFlush] sends it, and fails the connection if its ACK is not there [H2Settings.pingWait] after [now]. */
    override fun probe(now: Nanos): Unit = link.probe(now)

    // The connection takes responses while it can still write them: not once it failed or ended.
    private fun taking(): Boolean =
        link.conn == Conn.Preface || link.conn == Conn.Open || link.conn == Conn.Draining || link.conn == Conn.Closing

    // ── the Machine: the link reads and writes; the rules above are asked ─────────────────────────────────────────────

    override fun onBytes(
        input: Inlet,
        mark: Mark,
        now: Nanos,
    ): Want {
        offers++
        return link.onBytes(input, mark, now)
    }

    override fun onFlush(
        out: Outlet,
        now: Nanos,
    ): Next = link.onFlush(out, now)

    /** In place of a flush: whoever watches the link saw the peer take nothing for [lasted], of the [limit] it had, and the connection ends. */
    @InternalHttpApi
    public fun sendStalled(
        lasted: Duration,
        limit: Duration,
    ): Next = link.sendStalled(lasted, limit)

    override fun onEnd(
        end: Failure,
        now: Nanos,
    ): Unit = link.onEnd(end, now)

    override fun toString(): String = "H2Server(conn=${link.conn}, active=$active, highest=$highest)"

    // ── frames in ────────────────────────────────────────────────────────────────────────────────────────────────

    internal fun fail(why: H2Violation): Int = link.fail(why)

    // The frames the link leaves to the stream rules: RST_STREAM, PRIORITY, PUSH_PROMISE (a client never pushes) and the unknown,
    // which §4.1 and §5.5 say to ignore.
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
                if (slot === NoServerSlot) return STEP_ON
                onReset(slot, H2Code.decode(b.getInt(start).toLong() and 0xFFFF_FFFFL))
                // A reset of a stream whose handler started is cheap for the peer and dear for the server (CVE-2023-44487).
                link.chargeReset(H2Flood.RapidReset, H2Violation.Abuse.RapidReset)
            }
            // RFC 9113 §5.3.2 retired the priority tree: PRIORITY is read and ignored, on any stream but 0, an idle one included.
            PRIORITY -> {
                if (stream == 0) return fail(H2Violation.Frame.WrongStreamZero)
                if (!link.priorityMeter.spend(link.nowRaw)) {
                    link.tripped(H2Flood.Priority, link.priorityMeter.events, link.priorityMeter.limit)
                    return fail(H2Violation.Abuse.PriorityFlood)
                }
                if (length != 5) {
                    val slot = find(stream)
                    if (slot === NoServerSlot) return fail(H2Violation.Frame.FrameSizeForType)
                    streamError(slot, H2Violation.Frame.FrameSizeForType)
                }
                STEP_ON
            }
            PUSH_PROMISE -> fail(H2Violation.Frame.PushDisabled)
            else -> STEP_ON // §4.1, §5.5: unknown frame types are ignored.
        }

    // §6.9.2: a change of the peer's INITIAL_WINDOW_SIZE moves every open stream's send window by the difference.
    internal fun shiftWindows(delta: Long): Int {
        for (slot in slots) {
            if (slot.id == 0 || slot.retired == Owed.Yes) continue
            slot.sendWindow += delta
            if (slot.sendWindow > MAX_WINDOW) return STEP_FAILED
        }
        return STEP_ON
    }

    internal fun onWindowUpdate(
        stream: Int,
        increment: Long,
    ): Int {
        val slot = find(stream)
        if (slot === NoServerSlot || slot.reset == Owed.Yes) return STEP_ON
        if (increment == 0L) return streamError(slot, H2Violation.Flow.ZeroWindowIncrement)
        slot.sendWindow += increment
        if (slot.sendWindow > MAX_WINDOW) return streamError(slot, H2Violation.Flow.WindowOverflow)
        return STEP_ON
    }

    internal companion object {
        /** The least [weReset] holds: refused streams never had a place, and a small table refuses more than it has. */
        const val WE_RESET = 32
        const val OWED_RESETS = 32
    }
}
