@file:OptIn(
    com.ditchoom.buffer.InternalBufferApi::class,
    InternalHttpApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
    ExperimentalHttpApi::class,
)

package com.ditchoom.http.h2

import com.ditchoom.buffer.bytes
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.InternalHttpApi
import com.ditchoom.http.MessageContent
import com.ditchoom.http.h2.H2Link.Companion.CLOSED_CONNECTION
import com.ditchoom.http.h2.H2Link.Companion.CLOSED_NOT
import com.ditchoom.http.h2.H2Link.Companion.CLOSED_STREAM
import com.ditchoom.http.h2.H2Link.Companion.STEP_ON
import com.ditchoom.http.tell
import com.ditchoom.outcome.End
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.Level
import com.ditchoom.sansio.Where

// ── streams ──────────────────────────────────────────────────────────────────────────────────────────────────

// The request is whole: its content ended, with its trailers. The response may already be on its way, or not yet given.
internal fun H2Server.completeRequest(
    slot: ServerSlot,
    trailers: Fields,
) {
    slot.flow.handUpRest { slot.events.piece(it) }
    if (slot.reset == Owed.Yes) return
    slot.receive = Receive.Done
    link.notePeerClosed(slot.id, reset = false)
    slot.contentEnded = Owed.Yes
    slot.events.contentEnded(End.PeerFinished, trailers)
}

internal fun H2Server.streamError(
    slot: ServerSlot,
    why: H2Violation,
): Int {
    resetStream(slot, why.code, why)
    // A reset the peer's frame earned costs it nothing: it feeds the bucket of resets ("MadeYouReset", CVE-2025-8671).
    return link.chargeReset(H2Flood.MadeYouReset, H2Violation.Abuse.MadeYouReset)
}

// Ends [slot] with RST_STREAM([code]), written by the next flush: both directions end, a response held back is dropped.
internal fun H2Server.resetStream(
    slot: ServerSlot,
    code: H2Code,
    end: End,
) {
    watch.tell(Http2, Level.Warning) { link -> H2StreamReset(Where.Stream(link, slot.id.toLong()), H2Side.Us, code, end) }
    endExchange(slot, end)
    slot.send = Send.Done
    slot.receive = Receive.Done
    slot.reset = Owed.Yes
    slot.resetCode = code
    slot.content = MessageContent.None
    dropPending(slot)
    if (dataSlot === slot) {
        // The rest of the frame in progress is read and dropped: its window goes back to the connection now.
        link.connConsumed += link.dataLeft
        dataSlot = NoServerSlot
    }
}

internal fun H2Server.onReset(
    slot: ServerSlot,
    code: H2Code,
) {
    watch.tell(Http2, Level.Warning) { link -> H2StreamReset(Where.Stream(link, slot.id.toLong()), H2Side.Peer, code, End.PeerReset(code)) }
    endExchange(slot, End.PeerReset(code))
    link.notePeerClosed(slot.id, reset = true)
    slot.send = Send.Done
    slot.receive = Receive.Done
    slot.reset = Owed.No
    release(slot)
}

// The exchange did not go on: what the caller still holds of the request is the connection's again now (Netty's rule on a
// stream's close), so a reset stream's pieces never hold the connection's window; their releases credit nothing.
internal fun H2Server.endExchange(
    slot: ServerSlot,
    end: End,
) {
    link.connConsumed += slot.flow.returnAll()
    val to = slot.events
    slot.events = NoRequestEvents
    watch.tell(Http2, Level.Warning) { link -> H2StreamEnded(Where.Stream(link, slot.id.toLong()), end, slot.received.bytes) }
    if (slot.contentEnded == Owed.No) {
        slot.contentEnded = Owed.Yes
        slot.flow.handUpRest { to.piece(it) }
        to.contentEnded(end, Fields.Empty)
    }
    to.ended(end)
}

// Takes the octets callers released since the last flush: to the stream still reading them and to the connection.
internal fun H2Server.collectCredit() {
    for (slot in slots) {
        if (slot.id == 0) continue
        val flow = slot.flow
        val released = flow.credit.take().inWholeBytes
        // After the credit was taken: a release that this does not see has the lane woken again.
        flow.handUpDue { slot.events.piece(it) }
        if (released == 0L) continue
        flow.held -= released
        if (flow.connection == ConnCredit.OnRelease) link.connConsumed += released
        if (slot.receive == Receive.Body && slot.reset == Owed.No) slot.consumed += released
    }
    var i = 0
    while (i < heldFlows.size) {
        val flow = heldFlows[i]
        val released = flow.credit.take().inWholeBytes
        flow.held -= released
        if (flow.connection == ConnCredit.OnRelease) link.connConsumed += released
        if (flow.held == 0L) {
            heldFlows[i] = heldFlows[heldFlows.size - 1]
            heldFlows.removeAt(heldFlows.size - 1)
            spareFlows.add(flow)
        } else {
            i++
        }
    }
}

internal fun H2Server.endAll(end: End) {
    for (slot in slots) {
        if (slot.id == 0) continue
        // The connection is gone: no place is worth holding for a handler.
        slot.handler = Handler.Returned
        if (slot.retired == Owed.Yes) {
            vacate(slot)
            continue
        }
        endExchange(slot, end)
        slot.send = Send.Done
        slot.receive = Receive.Done
        slot.reset = Owed.No
        release(slot)
    }
}

// The stream is over: its state goes, and its place with it unless its handler is still running and the table counts handlers.
internal fun H2Server.release(slot: ServerSlot) {
    if (slot.id == 0 || slot.retired == Owed.Yes) return
    clear(slot)
    if (slot.handler == Handler.Running && settings.abuse.resetAccounting == ResetAccounting.UntilHandlerReturns) {
        slot.retired = Owed.Yes
        return
    }
    vacate(slot)
}

internal fun H2Server.vacate(slot: ServerSlot) {
    slot.id = 0
    slot.retired = Owed.No
    active--
}

internal fun H2Server.clear(slot: ServerSlot) {
    if (slot.flow.held != 0L) {
        // Pieces of this stream are still out: their flow waits for them, and the place takes a free one.
        heldFlows.add(slot.flow)
        slot.flow = if (spareFlows.isEmpty()) UploadFlow() else spareFlows.removeAt(spareFlows.size - 1)
    }
    slot.events = NoRequestEvents
    slot.content = MessageContent.None
    slot.head = NoResponse.head
    slot.interim = NoResponse.head
    slot.interimOwed = Owed.No
    slot.answered = Owed.No
    slot.contentEnded = Owed.No
    slot.reset = Owed.No
    slot.stalledAt = NOT_STALLED
    slot.heldAt = NOT_STALLED
    slot.starved = Owed.No
    dropPending(slot)
}

internal fun H2Server.freeSlot(): ServerSlot {
    for (slot in slots) if (slot.id == 0) return slot
    // Admission checks active against the slots before it asks: a slot is always free here.
    throw NoFreeSlot()
}

// The live stream [id]: a retired place (its stream is over, its handler is not) answers nothing.
internal fun H2Server.find(id: Int): ServerSlot {
    if (id == 0) return NoServerSlot // a free place has the id 0, and stream 0 is the connection
    for (slot in slots) if (slot.id == id && slot.retired == Owed.No) return slot
    return NoServerSlot
}

// ── refused and reset streams ────────────────────────────────────────────────────────────────────────────────

// Streams this side reset or refused, remembered so the frames the client had in flight are ignored, not a connection error (§5.1).
internal fun H2Server.noteReset(stream: Int) {
    weReset[weResetAt] = stream
    weResetAt = (weResetAt + 1) % weReset.size
}

internal fun H2Server.wasReset(stream: Int): Boolean {
    for (id in weReset) if (id == stream) return true
    return false
}

// A stream that never got a slot (refused for the limit, or a malformed request): RST_STREAM([code]) goes out with the next flush.
internal fun H2Server.refuse(
    stream: Int,
    why: H2Violation,
): Int = refuse(stream, why.code, why)

// No slot is free: the stream is refused so that the client may retry it (§5.1.2), which is no mistake of the peer's.
internal fun H2Server.refuseForRoom(stream: Int): Int = refuse(stream, H2Code.RefusedStream, End.WeReset(H2Code.RefusedStream))

private fun H2Server.refuse(
    stream: Int,
    code: H2Code,
    end: End,
): Int {
    if (owedCount == H2Server.OWED_RESETS) {
        link.tripped(H2Flood.ResetsOwed, owedCount.toLong(), H2Server.OWED_RESETS.toLong())
        return link.fail(H2Violation.Message.TooManyRefused)
    }
    // A request the peer got wrong is a reset it earned for nothing; one refused for want of room is not (its owed bound is the cap).
    if (code != H2Code.RefusedStream) {
        val step = link.chargeReset(H2Flood.MadeYouReset, H2Violation.Abuse.MadeYouReset)
        if (step != STEP_ON) return step
    }
    owedIds[owedCount] = stream
    owedCodes[owedCount] = code
    owedCount++
    noteReset(stream)
    watch.tell(Http2, Level.Warning) { link -> H2StreamReset(Where.Stream(link, stream.toLong()), H2Side.Us, code, end) }
    return STEP_ON
}

// §5.1, closed: a live stream whose request ended is closed to the peer's frames; one with no state is asked of the link's ring.
internal fun H2Server.closedKind(
    stream: Int,
    slot: ServerSlot,
): Int {
    if (slot !== NoServerSlot) return if (slot.receive == Receive.Done && slot.reset == Owed.No) CLOSED_STREAM else CLOSED_NOT
    return link.ringKind(stream)
}

internal fun H2Server.closedFrame(
    stream: Int,
    slot: ServerSlot,
    kind: Int,
): Int {
    if (kind == CLOSED_CONNECTION) return fail(H2Violation.Frame.StreamClosed)
    if (slot !== NoServerSlot) return streamError(slot, H2Violation.Frame.StreamClosed)
    val owed = link.oweClosed(stream)
    if (owed != STEP_ON) return owed
    return link.chargeReset(H2Flood.MadeYouReset, H2Violation.Abuse.MadeYouReset)
}
