@file:OptIn(
    com.ditchoom.buffer.InternalBufferApi::class,
    InternalHttpApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
    ExperimentalHttpApi::class,
)

package com.ditchoom.http.h2

import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.HttpWatch
import com.ditchoom.http.InternalHttpApi
import com.ditchoom.http.MessageContent
import com.ditchoom.http.NoExchangeOutlet
import com.ditchoom.http.h2.H2Wire.END_STREAM
import com.ditchoom.http.h2.H2Wire.FRAME_HEADER
import com.ditchoom.http.h2.H2Wire.RST_STREAM
import com.ditchoom.http.h2.H2Wire.frameHeader
import com.ditchoom.outcome.End
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.Outlet
import com.ditchoom.sansio.Put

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
        // A head that did not fit whole is still being written: no other frame may come before its block ends (§6.10).
        if (link.headOpen == Owed.Yes) {
            this.out = NoOutlet
            return
        }
    }
    val n = slots.size
    val first = turn
    turn = (turn + 1) % n
    for (k in 0 until n) {
        if (link.headOpen == Owed.Yes) break // trailers of the stream before are being written
        val slot = slots[(first + k) % n]
        if (slot.id == 0 || slot.reset == Owed.Yes) continue
        if (slot.send == Send.Content) {
            writing = slot
            if (slot.hasPending == Owed.No || link.drainPending(out, slot)) writeContent(slot)
            writing = NoSlot
        }
        if (watch !== HttpWatch.Off) link.noteStall(slot)
        // A reset that found no room is still owed: the slot keeps its place until the next flush writes it.
        if (slot.send == Send.Done && slot.receive == Receive.Done && slot.reset == Owed.No) release(slot)
    }
    this.out = NoOutlet
}

// The RST_STREAM [slot] owes, and the slot with it; false when [out] has no room yet.
internal fun H2Client.writeReset(
    out: Outlet,
    slot: Slot,
): Boolean {
    if (link.headOpen == Owed.Yes) return false // a header block half written takes no frame between its own (§6.10)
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
    } catch (e: HeadTooLarge) {
        resetStream(slot, H2Code.InternalError, e.end)
        writeReset(out, slot) // else the next flush sends it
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
    val endStream = slot.content === MessageContent.None
    val bound = if (extended === NoExtended) requestBound(request) else extendedBound(extended)
    val list = if (extended === NoExtended) requestList(request, scheme) else extendedList(extended)
    when (val fit = link.headFit(bound, list)) {
        is HeadFit.Over -> {
            // This request alone ends: nothing was written for it, and no id is owed.
            slot.send = Send.Done
            endExchange(slot, fit.end)
            release(slot)
            return true
        }
        HeadFit.Fits -> Unit
    }
    // The block is encoded once, and the encoder's table follows it: it is written whole, over as many flushes as it takes.
    if (out.buffer().remaining() < FRAME_HEADER + 1) return false
    link.encoder.begin()
    if (extended === NoExtended) heads.encodeRequest(request) else heads.encodeExtended(extended)
    link.encoder.end()
    link.startHead(out, slot.id, if (endStream) END_STREAM else 0)
    slot.send = if (endStream) Send.Done else Send.Content
    return true
}

internal fun H2Client.offerPiece(piece: ByteSegments): Put {
    val slot = writing
    if (slot === NoSlot) throw NoExchangeOutlet()
    return link.offerPiece(out, slot, piece)
}

internal fun H2Client.offerFinish(trailers: Fields): Put {
    val slot = writing
    if (slot === NoSlot) throw NoExchangeOutlet()
    val put = link.offerFinish(out, slot, trailers)
    // The content ended in order: it lends nothing any more, so the stream has no source left to tell.
    if (put == Put.Taken) slot.content = MessageContent.None
    return put
}
