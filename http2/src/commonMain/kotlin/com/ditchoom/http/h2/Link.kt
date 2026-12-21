@file:OptIn(com.ditchoom.buffer.InternalBufferApi::class, InternalHttpApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.http.h2

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.http.HttpLimit
import com.ditchoom.http.HttpWatch
import com.ditchoom.http.InternalHttpApi
import com.ditchoom.http.tell
import com.ditchoom.http.wants
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.LossKind
import com.ditchoom.outcome.PeerReason
import com.ditchoom.sansio.CloseAsker
import com.ditchoom.sansio.CloseWaits
import com.ditchoom.sansio.Inlet
import com.ditchoom.sansio.Level
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Next
import com.ditchoom.sansio.Outlet
import com.ditchoom.sansio.Want
import com.ditchoom.sansio.after
import com.ditchoom.sansio.asEnd
import com.ditchoom.sansio.peerReasonOf
import com.ditchoom.http.h2.H2Wire.ACK
import com.ditchoom.http.h2.H2Wire.CONTINUATION
import com.ditchoom.http.h2.H2Wire.DATA
import com.ditchoom.http.h2.H2Wire.DEFAULT_TABLE
import com.ditchoom.http.h2.H2Wire.END_HEADERS
import com.ditchoom.http.h2.H2Wire.ENCODER_TABLE
import com.ditchoom.http.h2.H2Wire.FRAME_HEADER
import com.ditchoom.http.h2.H2Wire.GOAWAY
import com.ditchoom.http.h2.H2Wire.HEADERS
import com.ditchoom.http.h2.H2Wire.MAX_WINDOW
import com.ditchoom.http.h2.H2Wire.PADDED
import com.ditchoom.http.h2.H2Wire.PING
import com.ditchoom.http.h2.H2Wire.PREFACE
import com.ditchoom.http.h2.H2Wire.PRIORITY_FLAG
import com.ditchoom.http.h2.H2Wire.RST_STREAM
import com.ditchoom.http.h2.H2Wire.SETTINGS
import com.ditchoom.http.h2.H2Wire.SETTINGS_ENABLE_CONNECT_PROTOCOL
import com.ditchoom.http.h2.H2Wire.SETTINGS_ENABLE_PUSH
import com.ditchoom.http.h2.H2Wire.SETTINGS_HEADER_TABLE_SIZE
import com.ditchoom.http.h2.H2Wire.SETTINGS_INITIAL_WINDOW_SIZE
import com.ditchoom.http.h2.H2Wire.SETTINGS_MAX_CONCURRENT_STREAMS
import com.ditchoom.http.h2.H2Wire.SETTINGS_MAX_FRAME_SIZE
import com.ditchoom.http.h2.H2Wire.SETTINGS_MAX_HEADER_LIST_SIZE
import com.ditchoom.http.h2.H2Wire.WINDOW_UPDATE
import com.ditchoom.http.h2.H2Wire.frameHeader
import com.ditchoom.http.h2.H2Wire.setting
import kotlin.time.Duration.Companion.nanoseconds

internal enum class Conn { Preface, Open, Draining, Closing, Closed, Failing, Failed, Ended, EndedFailed }

internal enum class Owed { No, Yes }

private enum class PingState { None, Owed, Sent }

/** Whether the client's 24-octet connection preface (RFC 9113 §3.4) is still to be read: only a [H2Role.Server] awaits it. */
private enum class Magic { Awaited, Read }

/**
 * The connection-level half of one HTTP/2 connection (RFC 9113), shared by both roles: frame framing, the preface, the
 * SETTINGS exchange and its deadline, PING and the PONG ring, GOAWAY state, the connection window, the HPACK pair, the
 * closed-stream ring and the owed-control bounds. What a frame means for one stream is the [streams] table's, the rules of
 * one role. A [Machine][com.ditchoom.sansio.Machine]'s three calls are this class's [onBytes], [onFlush] and [onEnd]; the role's
 * machine delegates to them.
 */
internal class H2Link(
    private val role: H2Role,
    val settings: H2Settings,
    factory: BufferFactory,
    val watch: HttpWatch,
    private val streams: H2Streams,
) {
    val decoder = HpackDecoder(settings.headerTableSize.toIntClamped(), settings.headLimits, factory)
    val encoder = HpackEncoder(ENCODER_TABLE, factory)
    val endLost = End.Lost(LossKind.Other)

    // ── the connection ───────────────────────────────────────────────────────────────────────────────────────────
    var conn = Conn.Preface
    private var magic = if (role == H2Role.Server) Magic.Awaited else Magic.Read
    private var prefaceSent = Owed.No
    private var failure: End = End.WeFinished
    var failCode: H2Code = H2Code.NoError
    private var goAway: End = End.WeFinished
    private var goAwayLast = Int.MAX_VALUE
    private var goAwayOwed = Owed.No
    private var closeAt = 0L
    private var peerFinished = Owed.No
    private var closedInOrder = Owed.No

    // Settings: the peer's arrived, ours acknowledged; until both, a deadline runs.
    private var peerSettings = Owed.No
    var ourAcked = Owed.No

    // RFC 8441 §3: the peer's SETTINGS_ENABLE_CONNECT_PROTOCOL, unknown until its first SETTINGS frame has been read.
    var connectProtocol: H2ConnectProtocol = H2ConnectProtocol.Unknown
    private var settingsAt = 0L
    private var acksOwed = 0
    var peerMaxStreams = Int.MAX_VALUE.toLong()
    var peerInitialWindow = H2Settings.DEFAULT_WINDOW.toLong()
    var peerMaxFrame = H2Settings.MIN_FRAME

    // Flow control: what the peer may still send us, what we may still send it.
    private var connReceive = settings.connectionWindow.inWholeBytes
    var connConsumed = 0L
    var connSend = H2Settings.DEFAULT_WINDOW.toLong()

    // PING: answers owed (a ring of payloads) and our own probe.
    private val pongs = LongArray(PONGS)
    private var pongFirst = 0
    private var pongCount = 0
    private var ping = PingState.None
    private var probePayload = 0L
    private var probeAt = 0L

    // The time of the turn being run, on the session's clock: stalls and pings tell how long they lasted from it. Turn code only.
    var nowRaw = 0L
    private var pingSentAt = 0L

    // ── reading ──────────────────────────────────────────────────────────────────────────────────────────────────
    var inData = 0
    var dataLeft = 0
    private var padLeft = 0
    private var dataFlags = 0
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
    }

    /**
     * How the connection ended, given [link], the end its link reported: a failure this side recorded (a violation, a
     * bound passed, a deadline) when there was one; the peer's GOAWAY when it sent one ([End.PeerClosed] with its
     * code, the debug data as the reason); else [link] itself.
     */
    fun verdict(link: Failure): Failure =
        when {
            conn == Conn.Failed || conn == Conn.EndedFailed -> failure
            goAwayLast != Int.MAX_VALUE -> goAway
            closedInOrder == Owed.Yes -> End.WeFinished
            else -> link
        }

    /** Records a PING as owed; [onFlush] sends it, and fails the connection if its ACK takes [H2Settings.pingWait]. */
    fun probe() {
        if (ping == PingState.None) ping = PingState.Owed
    }

    // ── inbound ──────────────────────────────────────────────────────────────────────────────────────────────────

    fun onBytes(
        input: Inlet,
        mark: Mark,
        now: Nanos,
    ): Want {
        nowRaw = now.raw
        if (conn == Conn.Failing || conn == Conn.Failed || conn == Conn.EndedFailed || conn == Conn.Ended) return stopped()
        val b = input.bytes
        if (magic == Magic.Awaited) {
            when (readMagic(b, mark)) {
                STEP_MORE -> return if (mark == Mark.Finished) peerFinishedAt(b.remaining().toLong(), PREFACE.length.toLong()) else wantMagic(b)
                STEP_FAILED -> return stopped()
                else -> Unit
            }
        }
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

    // §3.4: a server reads the client's 24-octet magic before any frame; octets that already differ from it are no preface.
    // STEP_ON once read (the buffer is past it), STEP_MORE while a prefix of it has arrived, STEP_FAILED when it is not the magic.
    private fun readMagic(
        b: ReadBuffer,
        mark: Mark,
    ): Int {
        val at = b.position()
        val have = minOf(b.remaining(), PREFACE.length)
        for (i in 0 until have) {
            if (b[at + i].toInt() != PREFACE[i].code) {
                fail(H2Violation.Settings.PrefaceNotSettings).discard()
                return STEP_FAILED
            }
        }
        if (have < PREFACE.length) return STEP_MORE
        b.position(at + PREFACE.length)
        magic = Magic.Read
        return STEP_ON
    }

    private fun wantMagic(b: ReadBuffer): Want = if (b.remaining() == 0) Want.More else Want.atLeast(PREFACE.length.bytes)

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
            WINDOW_UPDATE -> onWindowUpdate(b, stream, start, length)
            else -> streams.frame(b, type, flags, stream, start, end)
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
        if (stream and 1 == 0 || streams.isIdle(stream)) return fail(H2Violation.Frame.IdleStream)
        // The header block is still decoded below (the table must follow the encoder): only the reply differs.
        val step = streams.headersStart(stream)
        if (step != STEP_ON) return step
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
        if (flags and END_HEADERS != 0) return streams.block(b, from, to, stream, flags)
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
        return streams.block(block, 0, block.position(), stream, blockFlags)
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
        if (streams.isIdle(stream)) return fail(H2Violation.Frame.IdleStream)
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
        val step = streams.dataStart(stream, length, padded, pad)
        if (step != STEP_ON) return step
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
            if (streams.dataBytes(input, n) == DATA_STOPPED) return STEP_ON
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
        return streams.dataEnd(dataFlags)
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
                // §6.5.2: a client may send 0 or 1; a server must never see a 1 (it never pushes), so a client hears nothing but 0.
                SETTINGS_ENABLE_PUSH ->
                    when (role) {
                        H2Role.Client -> if (value != 0L) return fail(H2Violation.Settings.SettingValue)
                        H2Role.Server -> if (value > 1L) return fail(H2Violation.Settings.SettingValue)
                    }
                SETTINGS_MAX_CONCURRENT_STREAMS -> peerMaxStreams = value
                SETTINGS_INITIAL_WINDOW_SIZE -> {
                    if (value > MAX_WINDOW) return fail(H2Violation.Flow.WindowOverflow)
                    val delta = value - peerInitialWindow
                    peerInitialWindow = value
                    if (streams.shiftSendWindows(delta) == STEP_FAILED) return fail(H2Violation.Flow.WindowOverflow)
                }
                SETTINGS_MAX_FRAME_SIZE -> {
                    if (value !in H2Settings.MIN_FRAME..H2Settings.MAX_FRAME) return fail(H2Violation.Settings.SettingValue)
                    peerMaxFrame = value.toInt()
                }
                SETTINGS_ENABLE_CONNECT_PROTOCOL ->
                    // RFC 8441 §3: a server's setting. A client sending it is meaningless and ignored.
                    if (role == H2Role.Client) {
                        // 0 or 1; an endpoint MUST NOT send 0 after it sent 1.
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
        // §6.8: streams above the last id were not processed.
        val cut = streams.goAwayCut(goAwayLast)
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
        if (streams.isIdle(stream)) return fail(H2Violation.Frame.IdleStream)
        return streams.windowUpdate(stream, increment)
    }

    private fun peerFinishedAt(
        unread: Long,
        expected: Long,
    ): Want {
        if (inData != 0 || inBlock != 0 || unread > 0) {
            val got = unread
            return failBound(End.Truncated(H2Frame.Frame, maxOf(expected, got + 1), got)).let { stopped() }
        }
        // The peer finished between frames: no stream in flight can complete now.
        peerFinished = Owed.Yes
        streams.endAll(endLost)
        return Want.More
    }

    // ── outbound ─────────────────────────────────────────────────────────────────────────────────────────────────

    fun onFlush(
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
        streams.writeStreams(out)
        if (goAwayOwed == Owed.Yes && conn == Conn.Closing) {
            if (!writeGoAway(out, failCode)) return deadlines(now)
            goAwayOwed = Owed.No
        }
        if ((conn == Conn.Closing || conn == Conn.Draining || peerFinished == Owed.Yes) && streams.active() == 0 && goAwayOwed == Owed.No) {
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
    }

    // §3.4: the client writes the magic then SETTINGS; the server writes SETTINGS first. Both raise the connection window.
    private fun writePreface(out: Outlet): Boolean {
        val update = settings.connectionWindow.toIntClamped() - H2Settings.DEFAULT_WINDOW
        val magicSize = if (role == H2Role.Client) PREFACE.length else 0
        val need = magicSize + FRAME_HEADER + 6 * 5 + if (update > 0) FRAME_HEADER + 4 else 0
        val w = out.buffer()
        if (w.remaining() < need) return false
        if (role == H2Role.Client) for (c in PREFACE) w.writeByte(c.code.toByte())
        val first = if (role == H2Role.Client) SETTINGS_ENABLE_PUSH else SETTINGS_MAX_CONCURRENT_STREAMS
        val firstValue = if (role == H2Role.Client) 0 else settings.maxConcurrentStreams
        watch.tell(Http2, Level.Info) { link ->
            H2SettingsSent(
                link,
                H2Side.Us,
                listOf(
                    H2Setting(H2SettingId(first), firstValue.toLong()),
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
        setting(w, first, firstValue)
        setting(w, SETTINGS_INITIAL_WINDOW_SIZE, settings.streamWindow.toIntClamped())
        setting(w, SETTINGS_MAX_FRAME_SIZE, settings.maxFrameSize.toIntClamped())
        setting(w, SETTINGS_HEADER_TABLE_SIZE, settings.headerTableSize.toIntClamped())
        setting(w, SETTINGS_MAX_HEADER_LIST_SIZE, settings.headLimits.maxHeadBytes.toIntClamped())
        if (update > 0) {
            frameHeader(w, 4, WINDOW_UPDATE, 0, 0)
            w.writeInt(update)
        }
        // Until the peer acknowledges, it may encode with the default table (RFC 7541 §4.2, RFC 9113 §6.5.3).
        decoder.sizeLimit = maxOf(settings.headerTableSize.toIntClamped(), DEFAULT_TABLE)
        return true
    }

    // Answers false when the link had no room for everything owed.
    private fun writeControl(
        out: Outlet,
        now: Nanos,
    ): Boolean {
        streams.collectCredit()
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
        // Half the window owed back, as usual; or, once held pieces pin part of the window, as much owed as the peer has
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
        return streams.writeControl(out)
    }

    private fun writeGoAway(
        out: Outlet,
        code: H2Code,
    ): Boolean {
        val w = out.buffer()
        if (w.remaining() < FRAME_HEADER + 8) return false
        frameHeader(w, 8, GOAWAY, 0, 0)
        w.writeInt(streams.lastStreamId())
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
                failBound(End.Lost(LossKind.HandshakeUnanswered)).discard() // the peer's preface, or its ACK of ours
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
        if (owedClosedCount == OWED_CLOSED) return fail(H2Violation.Frame.StreamClosed)
        owedClosed[owedClosedCount++] = stream
        return STEP_ON
    }

    // ── failing ──────────────────────────────────────────────────────────────────────────────────────────────────

    private fun failNow(why: H2Violation): Want {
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

    private fun stopped(): Want = Want.stop(failCode)

    /** The connection's own state, for a machine's `toString`. */
    override fun toString(): String = "H2Link($role, conn=$conn)"

    companion object {
        const val PONGS = 16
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

        fun Int.discard() = Unit
    }
}
