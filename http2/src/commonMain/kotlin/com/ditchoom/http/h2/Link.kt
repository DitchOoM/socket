@file:OptIn(com.ditchoom.buffer.InternalBufferApi::class, InternalHttpApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.http.h2

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.http.FieldHiding
import com.ditchoom.http.HttpLimit
import com.ditchoom.http.HttpWatch
import com.ditchoom.http.InternalHttpApi
import com.ditchoom.http.h2.H2Wire.DEFAULT_TABLE
import com.ditchoom.http.h2.H2Wire.ENCODER_TABLE
import com.ditchoom.http.server.ServerWaits
import com.ditchoom.http.tell
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.LossKind
import com.ditchoom.outcome.PeerReason
import com.ditchoom.sansio.CloseAsker
import com.ditchoom.sansio.CloseWaits
import com.ditchoom.sansio.Level
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Next
import com.ditchoom.sansio.Outlet
import com.ditchoom.sansio.Want
import com.ditchoom.sansio.after
import com.ditchoom.sansio.asEnd
import com.ditchoom.sansio.peerReasonOf
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

internal enum class Conn { Preface, Open, Draining, Closing, Closed, Failing, Failed, Ended, EndedFailed }

internal enum class Owed { No, Yes }

internal enum class PingState { None, Owed, Sent }

/**
 * How far a server's two-step GOAWAY (RFC 9113 §6.8) has come: [None] before it was asked to close, [Announce] while the first
 * GOAWAY (last-stream-id 2^31-1) is owed, [Announced] once it was written and the connection waits one round trip, and [Final]
 * once the GOAWAY with the id of the last stream taken is owed or written. A client closes in one step: it stays [None].
 */
internal enum class Goodbye { None, Announce, Announced, Final }

/** Whether the client's 24-octet connection preface (RFC 9113 §3.4) is still to be read: only a [H2Role.Server] awaits it. */
internal enum class Magic { Awaited, Read }

/**
 * The connection-level half of one HTTP/2 connection (RFC 9113), shared by both roles: frame framing, the preface, the
 * SETTINGS exchange and its deadline, PING and the PONG ring, GOAWAY state, the connection window, the HPACK pair, the
 * closed-stream ring and the owed-control bounds. What a frame means for one stream is the [streams] table's, the rules of
 * one role. A [Machine][com.ditchoom.sansio.Machine]'s three calls are this class's [onBytes], [onFlush] and [onEnd]; the role's
 * machine delegates to them.
 */
internal class H2Link(
    val role: H2Role,
    val settings: H2Settings,
    private val factory: BufferFactory,
    val watch: HttpWatch,
    val streams: H2Streams,
    /** Whether this side, as a server, enables the extended CONNECT method (RFC 8441 §3): it advertises SETTINGS_ENABLE_CONNECT_PROTOCOL. */
    val extendedConnect: ExtendedConnectUse = ExtendedConnectUse.Off,
    /** How a server waits between its two GOAWAYs. */
    val goodbyeGap: GoodbyeGap = GoodbyeGap.OneRoundTrip,
    /** What a peer may cost this side before the connection ends (RFC 9113 §10.5); a client keeps the defaults. */
    val abuse: H2AbuseLimits = H2AbuseLimits.Default,
    /** How long a frame that has begun, and a header block with every frame of it, may take until it is whole. */
    val wholeWait: Duration = PEER_WAIT,
    /** How long the peer may take nothing of what this side has to write. */
    val takeWait: Duration = PEER_WAIT,
    /** What a recording of this connection has in the place of secret fields; a connection that is not recorded hides nothing. */
    hiding: FieldHiding = FieldHiding.Off,
) {
    val blocks: BlocksRead = if (hiding is FieldHiding.On) BlocksRead.On(hiding, factory) else BlocksRead.Off

    // A server answers a header section over its list size with 431 and keeps the connection (it decodes and drops the rest of it).
    // Until the peer acknowledges our SETTINGS it may use the default table (RFC 9113 §6.5.3), so the table is never below it: a
    // setting under 4096 is held to once it is acknowledged ([decoder]'s size limit), not by the memory of the table.
    val decoder =
        HpackDecoder(
            maxOf(settings.headerTableSize.toIntClamped(), DEFAULT_TABLE),
            settings.headLimits,
            factory,
            if (role == H2Role.Server) Owed.Yes else Owed.No,
            blocks,
        )
    val encoder =
        HpackEncoder(ENCODER_TABLE, factory, if (hiding is FieldHiding.On) BlocksWritten.On(hiding, factory) else BlocksWritten.Off)
    val endLost = End.Lost(LossKind.Other)

    // ── the connection ───────────────────────────────────────────────────────────────────────────────────────────
    var conn = Conn.Preface
    var magic = if (role == H2Role.Server) Magic.Awaited else Magic.Read
    var prefaceSent = Owed.No
    var failure: End = End.WeFinished
    var failCode: H2Code = H2Code.NoError
    var goAway: End = End.WeFinished
    var goAwayLast = Int.MAX_VALUE
    var goAwayOwed = Owed.No
    var closeAt = 0L
    var peerFinished = Owed.No
    var closedInOrder = Owed.No
    var goodbye = Goodbye.None
    var goodbyeAt = 0L

    // Settings: the peer's arrived, ours acknowledged; until both, a deadline runs.
    var peerSettings = Owed.No
    var ourAcked = Owed.No

    // RFC 8441 §3: the peer's SETTINGS_ENABLE_CONNECT_PROTOCOL, unknown until its first SETTINGS frame has been read.
    var connectProtocol: H2ConnectProtocol = H2ConnectProtocol.Unknown
    var settingsAt = 0L
    var acksOwed = 0
    var peerMaxStreams = Int.MAX_VALUE.toLong()
    var peerInitialWindow = H2Settings.DEFAULT_WINDOW.toLong()
    var peerMaxFrame = H2Settings.MIN_FRAME

    // The peer's SETTINGS_MAX_HEADER_LIST_SIZE (RFC 9113 §6.5.2); unbounded until it said one.
    var peerMaxList = Long.MAX_VALUE

    // A header block encoded and not yet written whole (§6.10): it goes out as HEADERS then CONTINUATION frames, as the flushes give
    // room, with no other frame between. [headAt] octets of the encoder's block are out. The block is finished whatever happens to its
    // stream: the HPACK tables of both ends have taken it in already.
    var headOpen = Owed.No
    var headStream = 0
    var headFlags = 0
    var headAt = 0

    // The highest stream with an octet of its HEADERS on the wire. Heads go out in stream order, so to the peer every stream of ours above
    // it is still idle (§5.1), whether or not it has an id here.
    var lastBegun = 0

    // The smallest DATA frame a server writes while more waits; a client writes any size.
    val minSend = if (role == H2Role.Server) abuse.minDataFrame.toIntClamped() else 1
    val smallMeter = Meter.of(abuse.smallFrames)

    // Flow control: what the peer may still send us, what we may still send it.
    var connReceive = settings.connectionWindow.inWholeBytes

    /**
     * Octets owed back to the peer for the connection. The two roles owe them at different times:
     * - A client as the octets arrive ([H2Client.beginData]). Back pressure is each stream's own window, so an answer nobody reads never
     *   stops another call; what is held is bounded by the windows of the streams this side opens ([H2Settings.mostHeld]).
     * - A server as its handlers release them ([H2Server.collectCredit]). The peer opens the streams, so uploads nobody reads are at most
     *   one connection window, and they stop the other uploads of that connection.
     */
    var connConsumed = 0L
    var connSend = H2Settings.DEFAULT_WINDOW.toLong()

    // PING: answers owed (a ring of payloads) and our own probe.
    val pongs = LongArray(abuse.owedControl)
    var pongFirst = 0
    var pongCount = 0
    var ping = PingState.None
    var probePayload = 0L
    var probeAt = 0L

    // The time of the turn being run, on the session's clock: stalls and pings tell how long they lasted from it. Turn code only.
    var nowRaw = 0L
    var pingSentAt = 0L

    // How long the last probe's PING took to be answered, in nanoseconds: zero before any was. Turn code only.
    var roundTrip = 0L

    // The bounds of §10.5, counted on the turn's clock: resets (both ways), empty frames, PRIORITY frames.
    val resetMeter = Meter.of(abuse.resets)
    val emptyMeter = Meter.of(abuse.emptyFrames)
    val priorityMeter = Meter.of(abuse.priorityFrames)

    // Whether the observer was told reading is held back for owed answers (once for each stretch of holding).
    var holdTold = Owed.No

    // When the stretch of holding began, and for what: reading held longer than [ServerWaits.write] with what is owed still
    // not written ends the connection (a peer that sends and never reads must not keep its places for good).
    var holdAt = 0L
    var holdRow = H2Flood.Ping
    var holdCount = 0L
    var holdLimit = 0L

    // A header block half written that no flush could move on (the outlet is full): since when. It ends the connection after
    // [ServerWaits.write], as a hold does (a peer that stops reading in the middle of a head cannot keep it for good).
    var headStalled = Owed.No
    var headStalledAt = 0L

    // The header block being read: the CONTINUATION frames so far.
    var continuations = 0

    // What has begun to arrive and is not whole, a frame (for a server) or a header block with every frame of it: when it must be. One wait in
    // all, from the turn that read the first of it.
    var wholeDue = Long.MAX_VALUE

    /** The wait for the rest of a frame or a header block begins now, unless it has begun. */
    fun beginWholeWait() {
        if (wholeDue == Long.MAX_VALUE) {
            wholeDue = Nanos(nowRaw).after(wholeWait).raw
            wholePausedAt = Long.MAX_VALUE
        }
    }

    /** Nothing is waited for: the frame is whole, or it is this side that does not read it. */
    fun endWholeWait() {
        wholeDue = Long.MAX_VALUE
        wholePausedAt = Long.MAX_VALUE
    }

    /** Since when this side has not been reading ([Outlet.readsStarved]) during the wait of [wholeDue], or [Long.MAX_VALUE] while it reads: the wait does not run meanwhile. */
    var wholePausedAt = Long.MAX_VALUE

    // The earliest a response waiting for a window is due to be reset: set by the stream table at each flush.
    var stallDue = Long.MAX_VALUE

    // ── reading ──────────────────────────────────────────────────────────────────────────────────────────────────
    var inData = 0
    var dataLeft = 0
    var padLeft = 0
    var dataFlags = 0

    // The header block being read across frames. Idle, it is [blockBase] octets (one frame, or the head bound when that is less);
    // a block that needs more takes a bigger buffer from the factory while it is read and gives it back when it is decoded, up to
    // [blockMost]: four times the head bound we advertise, since a Huffman string written at its worst takes up to 3.75 octets for
    // each octet it decodes to, so a block longer than that cannot be within the bound.
    val blockBase: Int =
        minOf(settings.maxFrameSize.toIntClamped(), settings.headLimits.maxHeadBytes.toIntClamped()) + 64
    val blockMost: Int =
        maxOf(blockBase.toLong(), minOf(settings.headLimits.maxHeadBytes.inWholeBytes * 4 + 64, Int.MAX_VALUE.toLong())).toInt()
    var block: PlatformBuffer = factory.allocate(blockBase.bytes)

    // What the factory gave for [blockBase] (a factory may round a capacity up): the size the idle buffer is, so a block that fits it
    // never frees and allocates again.
    private val blockIdle: Int = block.capacity
    var blockStream = 0
    var blockFlags = 0
    var inBlock = 0

    // §5.1, closed: the streams whose response the peer finished (END_STREAM) or reset, newest last, bounded: an id is stored as
    // is when the peer finished it and negated when the peer reset it. Written once per stream that ends and read only when a
    // frame names a stream with no live response, so the frame path pays nothing. What a frame other than PRIORITY, WINDOW_UPDATE
    // or RST_STREAM on such a stream earns: after END_STREAM on a stream both sides ended, a connection error of STREAM_CLOSED;
    // after the peer's RST_STREAM, or while only the peer's side ended, a stream error of STREAM_CLOSED. A stream this side reset
    // is in neither list: its frames in flight are ignored (their window credited). So is an id that fell out of the bounded
    // list (older than the last PEER_CLOSED finished streams): that is ignored too, which §5.1 allows a closed stream's late
    // frames, and costs no connection.
    val peerClosed = IntArray(PEER_CLOSED)
    var peerClosedAt = 0

    // Streams whose peer frame earned a stream error with no slot left to carry the RST_STREAM(STREAM_CLOSED): written by the
    // next flush. More than OWED_CLOSED of them unflushed is a peer flooding a closed stream: it fails the connection.
    val owedClosed = IntArray(OWED_CLOSED)
    var owedClosedCount = 0

    /** Makes room for a block of [need] octets, keeping the [block.position] octets held; false past [blockMost]. */
    fun growBlock(need: Int): Boolean {
        if (need <= block.capacity) return true
        if (need > blockMost) return false
        val used = block.position()
        val grown = factory.allocate(minOf(maxOf(need, block.capacity * 2), blockMost).bytes)
        grown.write(block, 0, used)
        block.freeNativeMemory()
        block = grown
        return true
    }

    /** The block was decoded (or dropped): a buffer grown for it goes back to the factory, the idle one is taken again. */
    fun settleBlock() {
        if (block.capacity <= blockIdle) return
        // Allocated first: a factory that throws leaves [block] the buffer it was, freed once at the end.
        val idle = factory.allocate(blockBase.bytes)
        block.freeNativeMemory()
        block = idle
    }

    // ── commands ─────────────────────────────────────────────────────────────────────────────────────────────────

    /** Closes the connection in order: GOAWAY now, no new streams, the link finished once the streams in flight end. */
    fun close(by: CloseAsker) {
        if (conn != Conn.Open && conn != Conn.Preface) return
        val inFlight = streams.active()
        watch.tell(Http2, Level.Info) { link ->
            H2CloseAsked(link, by, if (inFlight == 0) CloseWaits.Nothing else CloseWaits.StreamsInFlight, inFlight)
        }
        conn = Conn.Closing
        goAwayOwed = Owed.Yes
        failCode = H2Code.NoError
        if (role == H2Role.Server) goodbye = Goodbye.Announce
    }

    /**
     * How the connection ended, given [link], the end its link reported: a failure this side recorded (a violation, a
     * bound passed, a deadline) when there was one; the peer's GOAWAY when it sent one ([End.PeerClosed] with its
     * code, the debug data as the reason); else [link] itself.
     */
    fun verdict(link: Failure): Failure =
        when {
            conn == Conn.Failed || conn == Conn.EndedFailed -> failure
            goAway is End.PeerClosed -> goAway
            closedInOrder == Owed.Yes -> End.WeFinished
            else -> link
        }

    /**
     * Records a PING as owed; [onFlush] sends it, and fails the connection if its ACK is not there [H2Settings.pingWait] after [now]: a
     * link that takes no octets for that long is as dead as one that answers none.
     */
    fun probe(now: Nanos) {
        if (ping != PingState.None) return
        ping = PingState.Owed
        probeAt = now.after(settings.pingWait).raw
    }

    // ── inbound ──────────────────────────────────────────────────────────────────────────────────────────────────

    // ── outbound ─────────────────────────────────────────────────────────────────────────────────────────────────

    fun onFlush(
        out: Outlet,
        now: Nanos,
    ): Next {
        nowRaw = now.raw
        val headWaitRuns = wholePausedAt == Long.MAX_VALUE && (conn == Conn.Open || conn == Conn.Closing || conn == Conn.Draining)
        if (now.raw >= wholeDue && headWaitRuns) {
            // The frame or the block was not whole in time: a head that dribbles in holds its octets and its place for as long as it likes.
            tripped(H2Flood.Continuation, continuations.toLong(), wholeWait.inWholeMilliseconds)
            fail(H2Violation.Abuse.HeadTimeout).discard()
        }
        if (wholeDue != Long.MAX_VALUE) {
            // A head the peer is slow with is waited for; one this side does not read (every receive chunk held) is not the peer's.
            if (out.readsStarved) {
                if (wholePausedAt == Long.MAX_VALUE) wholePausedAt = now.raw
            } else if (wholePausedAt != Long.MAX_VALUE) {
                wholeDue += now.raw - wholePausedAt
                wholePausedAt = Long.MAX_VALUE
            }
        }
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
        // A header block half written is finished first: nothing else may stand between its frames (§6.10).
        if (headOpen == Owed.Yes && !continueHead(out)) return deadlines(now)
        if (!writeControl(out, now)) return deadlines(now)
        if (conn == Conn.Failing) return failFlush(out, now)
        streams.writeStreams(out)
        if (headOpen == Owed.Yes) return deadlines(now)
        // A peer that finished its direction answers no PING: the round trip the goodbye waits for is not coming, and the last GOAWAY goes out.
        if (goodbye == Goodbye.Announced && peerFinished == Owed.Yes) {
            ping = PingState.None
            finalGoAway()
        }
        if (goodbye == Goodbye.Announced && goodbyeGap is GoodbyeGap.Fixed && now.raw >= goodbyeAt) finalGoAway()
        if (goodbye == Goodbye.Announced && ping == PingState.Sent && now.raw >= probeAt) {
            // The goodbye's PING went unanswered: the last GOAWAY goes out all the same, it is no reason to fail the connection.
            ping = PingState.None
            finalGoAway()
        }
        if (goAwayOwed == Owed.Yes && conn == Conn.Closing) {
            val announce = goodbye == Goodbye.Announce
            if (!writeGoAway(out, failCode, if (announce) H2Wire.MAX_STREAM_ID else streams.lastStreamId())) return deadlines(now)
            goAwayOwed = Owed.No
            if (announce) announced(out, now)
        }
        if ((conn == Conn.Closing || conn == Conn.Draining || peerFinished == Owed.Yes) &&
            streams.active() == 0 &&
            goAwayOwed == Owed.No &&
            (goodbye == Goodbye.None || goodbye == Goodbye.Final)
        ) {
            out.cut(Mark.Finished)
            conn = Conn.Closed
            closedInOrder = Owed.Yes
            closeAt = now.after(settings.closeWait).raw
            return Next.wakeAt(Nanos(closeAt))
        }
        return deadlines(now)
    }

    fun onEnd(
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
        streams.endAll(streamEnd)
        // The link is over and nothing reads or writes again: what it took from the connection's factory goes back to it.
        decoder.release()
        encoder.release()
        block.freeNativeMemory()
    }

    fun failFlush(
        out: Outlet,
        now: Nanos,
    ): Next {
        // Our direction already finished in order (GOAWAY written, Finished cut): the outlet takes nothing more.
        if (closedInOrder == Owed.Yes) {
            conn = Conn.Failed
            return Next.abort(failCode)
        }
        // A header block half written is finished first: the GOAWAY may not stand between its frames, or the peer fails with PROTOCOL_ERROR
        // and never reads ours (RFC 9113 §6.10). With no room for it the block waits, for as long as a hold does, and then the link is cut.
        if (headOpen == Owed.Yes && !continueHead(out)) {
            val due = Nanos(headStalledAt).after(takeWait).raw
            return if (now.raw >= due) Next.abort(failCode) else Next.wakeAt(Nanos(due))
        }
        if (!writeGoAway(out, failCode)) return Next.Idle
        out.cut(Mark.Finished)
        conn = Conn.Failed
        closeAt = now.after(settings.closeWait).raw
        return Next.wakeAt(Nanos(closeAt))
    }

    // The first GOAWAY of a server's two is out: one round trip (a PING, whose ACK is the signal) or a fixed wait, then the last one.
    private fun announced(
        out: Outlet,
        now: Nanos,
    ) {
        goodbye = Goodbye.Announced
        when (val gap = goodbyeGap) {
            GoodbyeGap.OneRoundTrip -> {
                probe(now)
                writeProbe(out, now).discard()
            }
            is GoodbyeGap.Fixed -> goodbyeAt = now.after(gap.wait).raw
        }
    }

    /** The PING ACK (or the wait) the first GOAWAY awaited came: the GOAWAY with the id of the last stream taken is owed now. */
    fun finalGoAway() {
        if (goodbye != Goodbye.Announced) return
        goodbye = Goodbye.Final
        goAwayOwed = Owed.Yes
    }

    fun deadlines(now: Nanos): Next {
        var at = Long.MAX_VALUE
        // A time already past is no wake: the flush that was to act on it did not run (the head half written ahead of it), and waking at once
        // for it again and again would be a loop. The next flush that runs sees it.
        if (goodbye == Goodbye.Announced && goodbyeGap is GoodbyeGap.Fixed && goodbyeAt > now.raw) at = goodbyeAt
        if (wholeDue < at && wholePausedAt == Long.MAX_VALUE) at = wholeDue
        if (stallDue > now.raw && stallDue < at) at = stallDue
        if (headOpen == Owed.Yes && headStalled == Owed.Yes) {
            val due = Nanos(headStalledAt).after(takeWait).raw
            if (now.raw >= due) {
                // The block began and the peer's side takes no more of it; nothing else may be written until it ends, so no GOAWAY either.
                tripped(H2Flood.WindowStall, (now.raw - headStalledAt) / 1_000_000L, takeWait.inWholeMilliseconds)
                fail(H2Violation.Abuse.WindowStall).discard()
                return Next.abort(failCode)
            }
            if (due < at) at = due
        }
        if (holdTold == Owed.Yes) {
            val due = Nanos(holdAt).after(takeWait).raw
            if (now.raw >= due) {
                // What the peer made us owe was not written in the wait: its write side is not taking it.
                tripped(holdRow, holdCount, holdLimit)
                fail(H2Violation.Abuse.ResetsOwed).discard()
                return Next.abort(failCode)
            }
            if (due < at) at = due
        }
        if (peerSettings == Owed.No || ourAcked == Owed.No) {
            if (now.raw >= settingsAt) {
                failBound(End.Lost(LossKind.HandshakeUnanswered)).discard() // the peer's preface, or its ACK of ours
                failCode = H2Code.SettingsTimeout
                return Next.abort(failCode)
            }
            if (settingsAt < at) at = settingsAt
        }
        // A goodbye's PING is no reason to fail: once it is late the last GOAWAY goes out without it.
        if (ping == PingState.Sent || (ping == PingState.Owed && goodbye != Goodbye.Announced)) {
            if (now.raw >= probeAt) {
                failBound(End.Lost(LossKind.KeepAliveUnanswered)).discard()
                return Next.abort(failCode)
            }
            if (probeAt < at) at = probeAt
        }
        return if (at == Long.MAX_VALUE) Next.Idle else Next.wakeAt(Nanos(at))
    }

    /** The peer took nothing of what waits for it, for [lasted] of the [limit] it had: no GOAWAY could reach it, so the link is cut. */
    fun sendStalled(
        lasted: Duration,
        limit: Duration,
    ): Next {
        tripped(H2Flood.SendStall, lasted.inWholeMilliseconds, limit.inWholeMilliseconds)
        fail(H2Violation.Abuse.SendStall).discard()
        return Next.abort(failCode)
    }

    // ── closed streams ───────────────────────────────────────────────────────────────────────────────────────────

    /** A stream's response ended: the peer finished it, or reset it when [reset]. */
    fun notePeerClosed(
        stream: Int,
        reset: Boolean,
    ) {
        peerClosed[peerClosedAt] = if (reset) -stream else stream
        peerClosedAt = (peerClosedAt + 1) % PEER_CLOSED
    }

    /** What the ring says of [stream], which has no live state: [CLOSED_CONNECTION], [CLOSED_STREAM] or [CLOSED_NOT]. */
    fun ringKind(stream: Int): Int {
        for (id in peerClosed) {
            if (id == stream) return CLOSED_CONNECTION
            if (id == -stream) return CLOSED_STREAM
        }
        return CLOSED_NOT
    }

    /** A frame on a closed [stream] that has no place left to carry a reset: RST_STREAM(STREAM_CLOSED) is owed, bounded. */
    fun oweClosed(stream: Int): Int {
        if (owedClosedCount == OWED_CLOSED) {
            tripped(H2Flood.ResetsOwed, owedClosedCount.toLong(), OWED_CLOSED.toLong())
            return fail(H2Violation.Abuse.ResetsOwed)
        }
        owedClosed[owedClosedCount++] = stream
        return STEP_ON
    }

    // ── the bounds of RFC 9113 §10.5 ─────────────────────────────────────────────────────────────────────────────

    /** Tells the observer that [row] reached its bound: [count] against [limit]. */
    fun tripped(
        row: H2Flood,
        count: Long,
        limit: Long,
    ) {
        watch.tell(Http2, Level.Warning) { link -> H2Flooded(link, row, count, limit) }
    }

    /** One reset spent from the bucket for [row] (rapid reset or "MadeYouReset"): [STEP_ON], or the connection fails when the bucket is empty. */
    fun chargeReset(
        row: H2Flood,
        why: H2Violation,
    ): Int {
        if (resetMeter.spend(nowRaw)) return STEP_ON
        tripped(row, resetMeter.events, resetMeter.limit)
        return fail(why)
    }

    /** Reading is held back until the answers owed are written: told once for each stretch, never queued. */
    fun hold(
        row: H2Flood,
        count: Long = owedControlCount().toLong(),
        limit: Long = abuse.owedControl.toLong(),
    ): Want {
        // The frame is whole: it is this side that does not read it yet.
        endWholeWait()
        if (holdTold == Owed.No) {
            holdTold = Owed.Yes
            holdAt = nowRaw
            holdRow = row
            holdCount = count
            holdLimit = limit
            tripped(row, count, limit)
        }
        return Want.Hold
    }

    fun owedControlCount(): Int = maxOf(pongCount, acksOwed)

    // ── failing ──────────────────────────────────────────────────────────────────────────────────────────────────

    fun failNow(why: H2Violation): Want {
        fail(why).discard()
        return stopped()
    }

    fun fail(why: H2Violation): Int {
        failCode = why.code
        return failBound(why)
    }

    fun failBound(end: End.Broke): Int {
        if (conn == Conn.Failing || conn == Conn.Failed) return STEP_FAILED
        if (end is End.Truncated || end is End.Overrun) failCode = H2Code.ProtocolError
        watch.tell(Http2, Level.Problem) { link -> H2Refused(link, end) }
        failure = end
        conn = Conn.Failing
        inData = 0
        inBlock = 0
        streams.endAll(end)
        return STEP_FAILED
    }

    /** A header block overran [HttpLimit.HeadBytes]. */
    fun overrun(): Int = failBound(End.Overrun(HttpLimit.HeadBytes, settings.headLimits.maxHeadBytes.inWholeBytes))

    fun stopped(): Want = Want.stop(failCode)

    /** The connection's own state, for a machine's `toString`. */
    override fun toString(): String = "H2Link($role, conn=$conn)"

    companion object {
        /** How long a client waits for the server, for either: a server's waits are told ([ServerWaits]). */
        val PEER_WAIT = 30.seconds
        const val PEER_CLOSED = 32
        const val OWED_CLOSED = 8
        const val CLOSED_NOT = 0
        const val CLOSED_CONNECTION = 1
        const val CLOSED_STREAM = 2

        const val STEP_MORE = 0
        const val STEP_ON = 1
        const val STEP_FAILED = 2

        /** [H2Streams.dataBytes]: the octets were handed up or dropped; go on with the frame. */
        const val DATA_TAKEN = 0

        /** [H2Streams.dataBytes]: the stream ended the frame's reading (a reset); the link re-enters its loop. */
        const val DATA_STOPPED = 1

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
    }
}

internal fun Int.discard() = Unit

internal fun Boolean.discard() = Unit
