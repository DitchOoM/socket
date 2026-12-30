@file:OptIn(com.ditchoom.buffer.InternalBufferApi::class, InternalHttpApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.http.h2

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.http.InternalHttpApi
import com.ditchoom.http.h2.H2Link.Companion.DATA_STOPPED
import com.ditchoom.http.h2.H2Link.Companion.STEP_FAILED
import com.ditchoom.http.h2.H2Link.Companion.STEP_MORE
import com.ditchoom.http.h2.H2Link.Companion.STEP_ON
import com.ditchoom.http.h2.H2Link.Companion.reasonOf
import com.ditchoom.http.h2.H2Wire.ACK
import com.ditchoom.http.h2.H2Wire.CONTINUATION
import com.ditchoom.http.h2.H2Wire.DATA
import com.ditchoom.http.h2.H2Wire.END_HEADERS
import com.ditchoom.http.h2.H2Wire.END_STREAM
import com.ditchoom.http.h2.H2Wire.FRAME_HEADER
import com.ditchoom.http.h2.H2Wire.GOAWAY
import com.ditchoom.http.h2.H2Wire.HEADERS
import com.ditchoom.http.h2.H2Wire.MAX_WINDOW
import com.ditchoom.http.h2.H2Wire.PADDED
import com.ditchoom.http.h2.H2Wire.PING
import com.ditchoom.http.h2.H2Wire.PREFACE
import com.ditchoom.http.h2.H2Wire.PRIORITY_FLAG
import com.ditchoom.http.h2.H2Wire.PUSH_PROMISE
import com.ditchoom.http.h2.H2Wire.SETTINGS
import com.ditchoom.http.h2.H2Wire.SETTINGS_ENABLE_CONNECT_PROTOCOL
import com.ditchoom.http.h2.H2Wire.SETTINGS_ENABLE_PUSH
import com.ditchoom.http.h2.H2Wire.SETTINGS_HEADER_TABLE_SIZE
import com.ditchoom.http.h2.H2Wire.SETTINGS_INITIAL_WINDOW_SIZE
import com.ditchoom.http.h2.H2Wire.SETTINGS_MAX_CONCURRENT_STREAMS
import com.ditchoom.http.h2.H2Wire.SETTINGS_MAX_FRAME_SIZE
import com.ditchoom.http.h2.H2Wire.SETTINGS_MAX_HEADER_LIST_SIZE
import com.ditchoom.http.h2.H2Wire.WINDOW_UPDATE
import com.ditchoom.http.tell
import com.ditchoom.http.wants
import com.ditchoom.outcome.End
import com.ditchoom.sansio.Inlet
import com.ditchoom.sansio.Level
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Want
import kotlin.time.Duration.Companion.nanoseconds

/** What the link reads: frames, whole or in pieces, and what each means for the connection (RFC 9113 §4, §6). */

internal fun H2Link.onBytes(
    input: Inlet,
    mark: Mark,
    now: Nanos,
): Want {
    val told = blocks
    if (told !is BlocksRead.On) return readOffer(input, mark, now)
    told.offered(input)
    val want = readOffer(input, mark, now)
    told.left(input.bytes)
    return want
}

private fun H2Link.readOffer(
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
            return if (b.remaining() == 0) Want.More else restOfFrame(FRAME_HEADER)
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
                return restOfFrame(FRAME_HEADER + 1)
            }
            if (step == STEP_FAILED) return stopped()
            // Its payload is taken as it comes: how long that may take is for the reads of the content.
            endWholeWait()
            continue
        }
        if (b.remaining() < FRAME_HEADER + length) {
            if (mark == Mark.Finished) return peerFinishedAt(b.remaining().toLong(), FRAME_HEADER + length.toLong())
            return restOfFrame(FRAME_HEADER + length)
        }
        if (type == PING && flags and ACK == 0 && pongCount == pongs.size) return hold(H2Flood.Ping)
        if (type == SETTINGS && flags and ACK == 0 && acksOwed >= abuse.owedControl) return hold(H2Flood.Settings)
        // A request refused or answered 431 owes a RST_STREAM: at the bound the frames behind wait until those are written.
        if (type == HEADERS && streams.owedRefusals() >= H2Server.OWED_RESETS) {
            return hold(H2Flood.ResetsOwed, streams.owedRefusals().toLong(), H2Server.OWED_RESETS.toLong())
        }
        val start = at + FRAME_HEADER
        val end = start + length
        val told = blocks
        if (told is BlocksRead.On) told.frame()
        val step = onFrame(b, type, flags, stream, start, end)
        if (told is BlocksRead.On && step == STEP_FAILED && (type == HEADERS || type == CONTINUATION || type == PUSH_PROMISE)) {
            // Its pad length is part of why it may have failed.
            told.failed(minOf(start + if (flags and PADDED != 0) 1 else 0, end), end)
        }
        b.position(end)
        if (step == STEP_FAILED) return stopped()
        if (inBlock == 0) endWholeWait()
    }
    if (mark == Mark.Finished) return peerFinishedAt(0, 0)
    return Want.More
}

// A part of a frame is here, and the machine asks for all [octets] of it. A server waits [H2AbuseLimits.headWait] for the rest, however slowly
// it comes; a client's calls have their own waits, and a pause of the network inside a frame is no reason to give all of them up.
private fun H2Link.restOfFrame(octets: Int): Want {
    if (role == H2Role.Server) beginWholeWait()
    return Want.atLeast(octets.bytes)
}

// §3.4: a server reads the client's 24-octet magic before any frame; octets that already differ from it are no preface.
// STEP_ON once read (the buffer is past it), STEP_MORE while a prefix of it has arrived, STEP_FAILED when it is not the magic.
internal fun H2Link.readMagic(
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

internal fun H2Link.wantMagic(b: ReadBuffer): Want = if (b.remaining() == 0) Want.More else Want.atLeast(PREFACE.length.bytes)

internal fun H2Link.onFrame(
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
                    finalGoAway()
                    roundTrip = nowRaw - pingSentAt
                    val took = roundTrip.nanoseconds
                    watch.tell(Http2, Level.Info) { link -> H2PingAcked(link, took) }
                }
            } else {
                watch.tell(Http2, Level.Debug) { link -> H2PingReceived(link) }
                pongs[(pongFirst + pongCount) % pongs.size] = payload
                pongCount++
            }
            STEP_ON
        }
        GOAWAY -> onGoAway(b, stream, start, length)
        WINDOW_UPDATE -> onWindowUpdate(b, stream, start, length)
        else -> streams.frame(b, type, flags, stream, start, end)
    }
}

internal fun H2Link.onHeaders(
    b: ReadBuffer,
    flags: Int,
    stream: Int,
    start: Int,
    end: Int,
): Int {
    if (stream == 0) return fail(H2Violation.Frame.WrongStreamZero)
    // An even id is the server's to open; a client opens its streams with HEADERS, so for a server an idle stream is the usual case.
    if (stream and 1 == 0 || (role == H2Role.Client && streams.isIdle(stream))) return fail(H2Violation.Frame.IdleStream)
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
    val told = blocks
    if (told is BlocksRead.On) told.fragment(from, to)
    if (flags and END_HEADERS != 0) {
        if (to == from && !emptyMeter.spend(nowRaw)) return trippedEmpty()
        return streams.block(b, from, to, stream, flags)
    }
    if (to == from && !emptyMeter.spend(nowRaw)) return trippedEmpty()
    block.position(0)
    if (!growBlock(to - from)) return fail(H2Violation.Frame.HeaderBlockTooLarge)
    continuations = 0
    beginWholeWait()
    block.position(0)
    block.setLimit(block.capacity)
    block.write(b, from, to - from)
    inBlock = 1
    blockStream = stream
    blockFlags = flags
    return STEP_ON
}

internal fun H2Link.onContinuation(
    b: ReadBuffer,
    flags: Int,
    stream: Int,
    start: Int,
    end: Int,
): Int {
    if (inBlock == 0) return fail(H2Violation.Frame.ExpectedContinuation)
    val most = abuse.continuations
    if (most is H2Count.AtMost && ++continuations > most.count) {
        tripped(H2Flood.Continuation, continuations.toLong(), most.count.toLong())
        return fail(H2Violation.Abuse.ContinuationFlood)
    }
    if (!growBlock(block.position() + (end - start))) {
        tripped(H2Flood.Continuation, (block.position() + end - start).toLong(), blockMost.toLong())
        return fail(H2Violation.Abuse.ContinuationBytes)
    }
    if (end == start && !emptyMeter.spend(nowRaw)) return trippedEmpty()
    block.write(b, start, end - start)
    val told = blocks
    if (told is BlocksRead.On) told.fragment(start, end)
    if (flags and END_HEADERS == 0) return STEP_ON
    inBlock = 0
    val step = streams.block(block, 0, block.position(), stream, blockFlags)
    settleBlock()
    return step
}

internal fun H2Link.beginData(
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
    if (length == 0 && flags and END_STREAM == 0 && !emptyMeter.spend(nowRaw)) return trippedEmpty()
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

internal fun H2Link.readData(
    input: Inlet,
    b: ReadBuffer,
): Int {
    if (dataLeft > 0) {
        val n = minOf(dataLeft, b.remaining())
        if (n == 0) return STEP_MORE
        // Counted before it is handed up: whoever resets the stream meanwhile gives back what is left of the frame, and these are the flow's.
        dataLeft -= n
        if (streams.dataBytes(input, n) == DATA_STOPPED) return STEP_ON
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

internal fun H2Link.onSettings(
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
            SETTINGS_MAX_HEADER_LIST_SIZE -> peerMaxList = value // what a head of ours may be, by its list size (§6.5.2)
            else -> Unit // unknown ids are ignored (§6.5.2).
        }
    }
    peerSettings = Owed.Yes
    // RFC 8441 §3: the parameter's initial value is 0, so the first SETTINGS without it says "not enabled".
    if (connectProtocol == H2ConnectProtocol.Unknown) connectProtocol = H2ConnectProtocol.Disabled
    acksOwed++
    if (seen != null) watch.tell(Http2, Level.Info) { link -> H2SettingsSent(link, H2Side.Peer, seen) }
    return STEP_ON
}

internal fun H2Link.onGoAway(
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
    // A client's GOAWAY says nothing of the requests a server takes (it speaks of the streams the server opens, and a server opens none).
    if (role == H2Role.Client && (conn == Conn.Open || conn == Conn.Preface)) conn = Conn.Draining
    // §6.8: streams above the last id were not processed.
    val cut = streams.goAwayCut(goAwayLast)
    watch.tell(Http2, Level.Warning) { link -> H2GoAwayReceived(link, goAwayLast.toLong(), code, cut) }
    return STEP_ON
}

internal fun H2Link.onWindowUpdate(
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

internal fun H2Link.peerFinishedAt(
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

// The header block just decoded is nobody's: it was read for the table alone. One whose section is over [from] octets counts as an empty frame
// does, since its work follows the section's size and not the octets it came in.
internal fun H2Link.unwantedBlock(from: Long): Int = if (decoder.listBytes <= from || emptyMeter.spend(nowRaw)) STEP_ON else trippedEmpty()

/** For a stream that is over, or an interim head: what trailers and a hint take is less. */
internal const val UNWANTED_BLOCK = 1024L

/** For a request that is not taken: a head with its cookies is less, and a client may have sent many before it knew. */
internal const val UNWANTED_REQUEST = 16 * 1024L

// An empty frame found the bucket empty (CVE-2019-9518): the connection ends.
internal fun H2Link.trippedEmpty(): Int {
    tripped(H2Flood.EmptyFrames, emptyMeter.events, emptyMeter.limit)
    return fail(H2Violation.Abuse.EmptyFrames)
}
