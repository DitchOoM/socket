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
import com.ditchoom.http.h2.H2Wire.WINDOW_UPDATE
import com.ditchoom.http.h2.H2Wire.frameHeader
import com.ditchoom.http.tell
import com.ditchoom.outcome.End
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.Level
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Outlet
import com.ditchoom.sansio.Put
import com.ditchoom.sansio.Where
import com.ditchoom.sansio.after

/** The server's writing of responses: interim and final heads, then content as the windows and room allow (RFC 9113 §6.1, §6.2, §6.9). */

internal fun H2Server.writeStreams(out: Outlet) {
    this.out = out
    val n = slots.size
    val first = turn
    turn = (turn + 1) % n
    link.stallDue = Long.MAX_VALUE
    for (k in 0 until n) {
        if (link.headOpen == Owed.Yes) break // a header block half written takes no frame between its own (§6.10)
        val slot = slots[(first + k) % n]
        if (slot.id == 0 || slot.reset == Owed.Yes || slot.retired == Owed.Yes) continue
        if (slot.interimOwed == Owed.Yes && !writeInterim(out, slot)) continue
        if (link.headOpen == Owed.Yes) break
        if (slot.answered == Owed.Yes) {
            if (slot.send == Send.Head && !writeResponseHead(out, slot)) continue
            if (link.headOpen == Owed.Yes) break
            if (slot.send == Send.Content) {
                writing = slot
                if (slot.hasPending == Owed.No || link.drainPending(out, slot)) writeContent(slot)
                writing = NoServerSlot
            }
        }
        if (watch !== HttpWatch.Off) link.noteStall(slot)
        // A reset that found no room is still owed: the slot keeps its place until the next flush writes it.
        if (slot.send == Send.Done && slot.answered == Owed.Yes && slot.reset == Owed.No) {
            finishResponse(slot)
        } else if (slot.send == Send.Content) {
            watchWindow(slot)
        }
    }
    this.out = NoOutlet
}

// A response with content waiting for a window of a useful size (§2.6, CVE-2019-9511) is reset after [ServerWaits.write]:
// the wait is the peer's to end with a WINDOW_UPDATE.
internal fun H2Server.watchWindow(slot: ServerSlot) {
    if (slot.hasPending == Owed.No && slot.starved == Owed.No) {
        slot.heldAt = NOT_STALLED
        return
    }
    if (slot.heldAt == NOT_STALLED) slot.heldAt = link.nowRaw
    val due = Nanos(slot.heldAt).after(link.takeWait).raw
    if (link.nowRaw < due) {
        if (due < link.stallDue) link.stallDue = due
        return
    }
    link.tripped(H2Flood.WindowStall, (link.nowRaw - slot.heldAt) / 1_000_000L, link.takeWait.inWholeMilliseconds)
    resetStream(slot, H2Violation.Abuse.WindowStall.code, H2Violation.Abuse.WindowStall)
    writeReset(out, slot) // else the next flush sends it
}

// The response is whole on the wire. A request still being sent is stopped with RST_STREAM(NO_ERROR) (§8.1), unless it is a tunnel's; one that ended is done.
internal fun H2Server.finishResponse(slot: ServerSlot) {
    // A tunnel's request goes on after its response ended (RFC 9113 section 8.5): the exchange is over when the request is too.
    if (slot.receive == Receive.Body && slot.tunnel == Owed.Yes) return
    if (slot.receive == Receive.Body) {
        resetStream(slot, H2Code.NoError, End.WeFinished)
        writeReset(out, slot) // else the next flush sends it
        return
    }
    endExchange(slot, End.WeFinished)
    release(slot)
}

// The RST_STREAM [slot] owes, and the slot with it; false when [out] has no room yet.
internal fun H2Server.writeReset(
    out: Outlet,
    slot: ServerSlot,
): Boolean {
    if (link.headOpen == Owed.Yes) return false // a header block half written takes no frame between its own (§6.10)
    val w = out.buffer()
    if (w.remaining() < FRAME_HEADER + 4) return false
    frameHeader(w, 4, RST_STREAM, 0, slot.id)
    w.writeInt(slot.resetCode.wire.toInt())
    noteReset(slot.id)
    slot.reset = Owed.No
    release(slot)
    return true
}

// The control frames the streams owe: RST_STREAMs of streams with no slot, those of slots, and the credit of a request read from.
// False when [out] has no room.
internal fun H2Server.writeStreamControl(out: Outlet): Boolean {
    while (owedCount > 0) {
        val w = out.buffer()
        if (w.remaining() < FRAME_HEADER + 4) return false
        owedCount--
        frameHeader(w, 4, RST_STREAM, 0, owedIds[owedCount])
        w.writeInt(owedCodes[owedCount].wire.toInt())
    }
    while (owedLargeCount > 0) {
        if (!writeTooLarge(out, owedLarge[owedLargeCount - 1])) return false
        owedLargeCount--
    }
    for (slot in slots) {
        if (slot.id == 0 || slot.retired == Owed.Yes) continue
        if (slot.reset == Owed.Yes) {
            if (!writeReset(out, slot)) return false
            continue
        }
        if (slot.receive == Receive.Body && slot.consumed > 0 && slot.consumed >= protocol.streamWindow.inWholeBytes / 2) {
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

// The 431 for a request whose head was too large, and the RST_STREAM(NO_ERROR) that tells a client still sending to stop (§8.1);
// false, nothing written, when [out] has no room yet.
internal fun H2Server.writeTooLarge(
    out: Outlet,
    owed: Int,
): Boolean {
    val ended = owed > 0
    val stream = if (ended) owed else -owed
    val head = TooLarge.head
    if (!link.fitsBlock(out, responseBound(head) + FRAME_HEADER + 4)) return false
    link.encoder.begin()
    heads.encodeResponse(head)
    link.encoder.end()
    link.writeBlock(out, stream, END_STREAM)
    if (!ended) {
        val w = out.buffer()
        frameHeader(w, 4, RST_STREAM, 0, stream)
        w.writeInt(H2Code.NoError.wire.toInt())
    }
    watch.tell(Http2, Level.Info) { link -> H2StreamAnswered(Where.Stream(link, stream.toLong()), head.status.code) }
    return true
}

// A handler's content that throws (or a piece past the response's Content-Length) ends its own stream: RST_STREAM(INTERNAL_ERROR) goes
// out, so the client never reads the cut content as complete, and the exchange's events end with the throw. Nothing else ends.
internal fun H2Server.writeContent(slot: ServerSlot) {
    // The offer that is turned away says so again: a writer that gave up since waits for no window.
    slot.starved = Owed.No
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

internal fun H2Server.writeInterim(
    out: Outlet,
    slot: ServerSlot,
): Boolean {
    when (val fit = link.headFit(responseBound(slot.interim), responseList(slot.interim))) {
        is HeadFit.Over -> {
            resetStream(slot, H2Code.InternalError, fit.end)
            writeReset(out, slot) // else the next flush sends it
            return false
        }
        HeadFit.Fits -> Unit
    }
    if (out.buffer().remaining() < FRAME_HEADER + 1) return false
    link.encoder.begin()
    heads.encodeResponse(slot.interim)
    link.encoder.end()
    link.startHead(out, slot.id, 0)
    slot.interimOwed = Owed.No
    return true
}

internal fun H2Server.writeResponseHead(
    out: Outlet,
    slot: ServerSlot,
): Boolean {
    val head = slot.head
    val endStream = slot.content === MessageContent.None
    when (val fit = link.headFit(responseBound(head), responseList(head))) {
        is HeadFit.Over -> {
            resetStream(slot, H2Code.InternalError, fit.end)
            writeReset(out, slot) // else the next flush sends it
            return false
        }
        HeadFit.Fits -> Unit
    }
    if (out.buffer().remaining() < FRAME_HEADER + 1) return false
    link.encoder.begin()
    heads.encodeResponse(head)
    link.encoder.end()
    link.startHead(out, slot.id, if (endStream) END_STREAM else 0)
    slot.send = if (endStream) Send.Done else Send.Content
    watch.tell(Http2, Level.Info) { link -> H2StreamAnswered(Where.Stream(link, slot.id.toLong()), head.status.code) }
    return true
}

internal fun H2Server.offerPiece(piece: ByteSegments): Put {
    val slot = writing
    if (slot === NoServerSlot) throw NoExchangeOutlet()
    return link.offerPiece(out, slot, piece)
}

internal fun H2Server.offerFinish(trailers: Fields): Put {
    val slot = writing
    if (slot === NoServerSlot) throw NoExchangeOutlet()
    return link.offerFinish(out, slot, trailers)
}
