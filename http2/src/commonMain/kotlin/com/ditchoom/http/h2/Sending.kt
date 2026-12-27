@file:OptIn(
    com.ditchoom.buffer.InternalBufferApi::class,
    InternalHttpApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
    com.ditchoom.sansio.InternalSansIoApi::class,
    ExperimentalHttpApi::class,
)

package com.ditchoom.http.h2

import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.byteSegmentsOf
import com.ditchoom.buffer.pool.handleOf
import com.ditchoom.http.BodyBound
import com.ditchoom.http.BodyFit
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.HttpLimit
import com.ditchoom.http.InternalHttpApi
import com.ditchoom.http.h2.H2Wire.CONTINUATION
import com.ditchoom.http.h2.H2Wire.DATA
import com.ditchoom.http.h2.H2Wire.END_HEADERS
import com.ditchoom.http.h2.H2Wire.END_STREAM
import com.ditchoom.http.h2.H2Wire.FRAME_HEADER
import com.ditchoom.http.h2.H2Wire.HEADERS
import com.ditchoom.http.h2.H2Wire.frameHeader
import com.ditchoom.http.tell
import com.ditchoom.outcome.End
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.Level
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.Outlet
import com.ditchoom.sansio.Put
import com.ditchoom.sansio.Where
import kotlin.time.Duration.Companion.nanoseconds

/**
 * What a stream of either role needs to send content under flow control (RFC 9113 §5.2, §6.1, §6.9): its id, its send state and
 * window, the length it declared, and the piece the windows hold back. The client's [Slot] sends a request, the server's
 * [ServerSlot] a response; the functions below frame either, once, for the link both share.
 */
internal open class SendSide {
    var id = 0
    var send = Send.Done
    var reset = Owed.No
    var sendWindow = 0L
    var declared = BodyBound.None
    var offered = 0L

    // The handle of the content piece the windows hold back (owned: closed once sent, or when the stream goes), and how
    // much of it has gone ahead in frames already.
    var pending = 0L
    var pendingSent = 0
    var hasPending = Owed.No

    // When it began to wait for a send window (a time of the connection's clock), and which one; [NOT_STALLED] when it does not.
    var stalledAt = NOT_STALLED
    var stalledOn = H2Window.Stream

    // Content is waiting for a window of a useful size (the offer was turned away): what the server resets after [H2AbuseLimits.windowStallWait].
    var starved = Owed.No

    // Where the bytes that go into DATA frames are counted for the app (a call that asked for progress); [TransferMeter.Off] otherwise.
    var upload: com.ditchoom.sansio.TransferMeter = com.ditchoom.sansio.TransferMeter.Off

    /** [n] content bytes went into the output handed to the link: sent. A piece the windows hold back is still queued. */
    open fun wrote(n: Int) {
        val meter = upload
        if (meter !== com.ditchoom.sansio.TransferMeter.Off) meter.sent(n.toLong())
    }
}

// Tells when [slot] begins to wait for a window to open, and when it may send again: told only for a watched connection.
internal fun H2Link.noteStall(slot: SendSide) {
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

// What the stream may send now: both windows and the peer's frame size. A server sends no frame below [H2AbuseLimits.minDataFrame] while
// more waits (CVE-2019-9511: a window opened one octet at a time is waited out, not fed): [wanted] is what waits.
internal fun H2Link.allowed(
    slot: SendSide,
    wanted: Int = 1,
): Int {
    val window = minOf(slot.sendWindow, connSend)
    if (window <= 0) return 0
    val frame = minOf(window, peerMaxFrame.toLong()).toInt()
    if (frame >= minOf(wanted, minSend)) return frame
    // Below the smallest useful frame: a few are what a small window earns; once the bucket is empty the write waits.
    return if (smallMeter.has(nowRaw)) frame else 0
}

internal fun H2Link.spend(
    slot: SendSide,
    n: Int,
) {
    slot.sendWindow -= n
    connSend -= n
}

// DATA framing [piece] whole, linked by reference after its header (the link takes it over); false (nothing written,
// [piece] still the caller's) without room.
internal fun H2Link.linkData(
    out: Outlet,
    slot: SendSide,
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
    slot.wrote(n)
    return true
}

internal fun H2Link.drainPending(
    out: Outlet,
    slot: SendSide,
): Boolean {
    val piece = byteSegmentsOf(slot.pending)
    val n = piece.size.inWholeBytes.toInt()
    while (slot.pendingSent < n) {
        val left = n - slot.pendingSent
        val allowed = allowed(slot, left)
        if (allowed == 0) return false
        if (slot.pendingSent == 0 && left <= allowed) {
            // Whole, by reference: the link owns the piece from here.
            if (!linkData(out, slot, piece, 0)) return false
            slot.hasPending = Owed.No
            return true
        }
        val w = out.buffer()
        val take = minOf(allowed, left, w.remaining() - FRAME_HEADER)
        if (take <= 0) return false
        if (take < minOf(left, minSend)) smallMeter.spend(nowRaw)
        frameHeader(w, take, DATA, 0, slot.id)
        copyRange(piece, slot.pendingSent, take, w)
        slot.pendingSent += take
        spend(slot, take)
        slot.wrote(take)
    }
    dropPending(slot)
    return true
}

// The piece the windows held back goes: closed, as every owned piece is once the stream is done with it.
internal fun dropPending(slot: SendSide) {
    if (slot.hasPending == Owed.Yes) byteSegmentsOf(slot.pending).close()
    slot.hasPending = Owed.No
    slot.pending = 0L
    slot.pendingSent = 0
}

internal fun H2Link.offerPiece(
    out: Outlet,
    slot: SendSide,
    piece: ByteSegments,
): Put {
    if (slot.hasPending == Owed.Yes || slot.send != Send.Content) return Put.Full
    val n = piece.size.inWholeBytes.toInt()
    if (slot.declared.fitAfter(slot.offered + n) == BodyFit.Exceeds) throw slot.declared.mismatch(slot.offered + n)
    if (n == 0) {
        piece.close()
        return Put.Taken
    }
    val allowed = allowed(slot, n)
    if (allowed == 0) {
        slot.starved = Owed.Yes
        return Put.Full
    }
    slot.starved = Owed.No
    if (n <= allowed) {
        if (!linkData(out, slot, piece, 0)) return Put.Full
        slot.offered += n
        return Put.Taken
    }
    // Larger than the windows allow now: it is the stream's, sent as credit and room come.
    slot.offered += n
    slot.pending = handleOf(piece)
    slot.pendingSent = 0
    slot.hasPending = Owed.Yes
    drainPending(out, slot).discard()
    return Put.Taken
}

internal fun H2Link.offerFinish(
    out: Outlet,
    slot: SendSide,
    trailers: Fields,
): Put {
    if (slot.hasPending == Owed.Yes || slot.send != Send.Content) return Put.Full
    if (slot.declared.fitAtEnd(slot.offered) != BodyFit.Fits) throw slot.declared.mismatch(slot.offered)
    if (trailers.size == 0) {
        val w = out.buffer()
        if (w.remaining() < FRAME_HEADER) return Put.Full
        frameHeader(w, 0, DATA, END_STREAM, slot.id)
    } else {
        checkTrailers(trailers)
        when (val fit = headFit(fieldsBound(trailers), fieldsList(trailers))) {
            is HeadFit.Over -> throw HeadTooLarge(fit.end)
            HeadFit.Fits -> Unit
        }
        if (out.buffer().remaining() < FRAME_HEADER + 1) return Put.Full
        encoder.begin()
        for (i in 0 until trailers.size) encoder.field(trailers, i)
        encoder.end()
        startHead(out, slot.id, END_STREAM)
    }
    slot.send = Send.Done
    return Put.Taken
}

// Whether a block of at most [bound] octets fits now, as HEADERS and CONTINUATION frames.
internal fun H2Link.fitsBlock(
    out: Outlet,
    bound: Int,
): Boolean = out.buffer().remaining() >= bound + FRAME_HEADER * (bound / peerMaxFrame + 1)

internal fun H2Link.writeBlock(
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

/** Whether a head fits the bounds on it. */
internal sealed interface HeadFit {
    object Fits : HeadFit

    class Over(
        val end: End.Overrun,
    ) : HeadFit
}

/** A head or trailers over a bound of this connection or its peer: that exchange alone ends, with [end]. */
internal class HeadTooLarge(
    val end: End.Overrun,
) : IllegalStateException() {
    override fun toString(): String = "HeadTooLarge($end)"
}

/**
 * Whether a head of at most [bound] encoded octets and [list] octets by the peer's reckoning (RFC 9113 §6.5.2) may be written: the
 * block under [H2Settings.headLimits] (the bound this side holds its own heads to) and the list under the peer's
 * SETTINGS_MAX_HEADER_LIST_SIZE when it said one. Asked before the encoder runs: a block encoded must be sent.
 */
internal fun H2Link.headFit(
    bound: Int,
    list: Long,
): HeadFit {
    val own = settings.headLimits.maxHeadBytes.inWholeBytes
    if (bound > own) return HeadFit.Over(End.Overrun(HttpLimit.SentHeadBytes, own))
    if (list > peerMaxList) return HeadFit.Over(End.Overrun(HttpLimit.SentHeadBytes, peerMaxList))
    return HeadFit.Fits
}

/**
 * Starts writing the block [encoder] ended, as HEADERS (with [endStream] on it) then CONTINUATION frames up to END_HEADERS (§6.10):
 * as much as this flush has room for, the rest by [continueHead] at the next flush, before any other frame.
 */
internal fun H2Link.startHead(
    out: Outlet,
    stream: Int,
    endStream: Int,
) {
    headOpen = Owed.Yes
    headStream = stream
    headFlags = endStream
    headAt = 0
    headStalled = Owed.No
    continueHead(out).discard()
}

/** Writes what [out] has room for of the open block; true once the block is whole on the wire. */
internal fun H2Link.continueHead(out: Outlet): Boolean {
    val block = encoder.block
    val total = block.remaining()
    val w = out.buffer()
    val began = headAt
    while (headAt < total) {
        val room = w.remaining() - FRAME_HEADER
        // No piece smaller than MIN_HEAD_PIECE (the block's own end excepted): a few octets of room is not worth a frame header, and the
        // rest waits for the room of the next flush. The wait is bounded like any other (H2Link.deadlines).
        if (room < minOf(total - headAt, MIN_HEAD_PIECE)) {
            if (headAt > began) headStalled = Owed.No
            if (headStalled == Owed.No) {
                headStalled = Owed.Yes
                headStalledAt = nowRaw
            }
            return false
        }
        val n = minOf(total - headAt, peerMaxFrame, room)
        val first = headAt == 0
        val last = headAt + n == total
        val flags = (if (last) END_HEADERS else 0) or (if (first) headFlags else 0)
        frameHeader(w, n, if (first) HEADERS else CONTINUATION, flags, headStream)
        val at = w.position()
        w.write(block, headAt, n)
        val blocks = encoder.blocks
        if (blocks is BlocksWritten.On) blocks.written(out, headAt, headAt + n, at)
        headAt += n
        if (headStream > lastBegun) lastBegun = headStream
    }
    headOpen = Owed.No
    headStalled = Owed.No
    return true
}

/** The least octets of a header block one frame carries while more of it follows. */
private const val MIN_HEAD_PIECE = 256
