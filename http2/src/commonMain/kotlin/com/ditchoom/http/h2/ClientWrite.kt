@file:OptIn(com.ditchoom.buffer.InternalBufferApi::class, InternalHttpApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class, ExperimentalHttpApi::class)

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

private fun Put.discard() = Unit

private fun Boolean.discard() = Unit

/** The client's writing of requests: heads in stream order, content as the windows and room allow (RFC 9113 §6.1, §6.2, §6.9). */

internal fun H2Client.writeStreams(out: Outlet) {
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
internal fun H2Client.noteStall(slot: Slot) {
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
internal fun H2Client.writeReset(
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
internal fun H2Client.writeContent(slot: Slot) {
    try {
        slot.content.writeTo(contentOutlet)
    } catch (e: Exception) {
        resetStream(slot, H2Code.InternalError, End.Threw(e))
        writeReset(out, slot) // else the next flush sends it
    }
}

internal fun H2Client.writeRequestHead(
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

internal fun H2Client.drainPending(slot: Slot): Boolean {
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
internal fun H2Client.dropPending(slot: Slot) {
    if (slot.hasPending == Owed.Yes) byteSegmentsOf(slot.pending).close()
    slot.hasPending = Owed.No
    slot.pending = 0L
    slot.pendingSent = 0
}

internal fun H2Client.offerPiece(piece: ByteSegments): Put {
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

internal fun H2Client.offerFinish(trailers: Fields): Put {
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
internal fun H2Client.allowed(slot: Slot): Int {
    val window = minOf(slot.sendWindow, link.connSend)
    if (window <= 0) return 0
    return minOf(window, link.peerMaxFrame.toLong()).toInt()
}

// DATA framing [piece] whole, linked by reference after its header (the link takes it over); false (nothing written,
// [piece] still the caller's) without room.
internal fun H2Client.linkData(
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

internal fun H2Client.spend(
    slot: Slot,
    n: Int,
) {
    slot.sendWindow -= n
    link.connSend -= n
}

// Whether a block of at most [bound] octets fits now, as HEADERS and CONTINUATION frames.
internal fun H2Client.fitsBlock(
    out: Outlet,
    bound: Int,
): Boolean = out.buffer().remaining() >= bound + FRAME_HEADER * (bound / link.peerMaxFrame + 1)

internal fun H2Client.writeBlock(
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
