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
import com.ditchoom.outcome.LossKind
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.Level
import com.ditchoom.sansio.Where

// ── streams ──────────────────────────────────────────────────────────────────────────────────────────────────

internal fun H2Client.completeResponse(
    slot: Slot,
    trailers: Fields,
) {
    slot.receive = Receive.Done
    link.notePeerClosed(slot.id, reset = false)
    tellEnd(slot, End.PeerFinished, trailers)
    if (slot.stopped == Owed.Yes) {
        // RFC 9113 §8.1: the response is whole and the request is not: only this stream ends, without error.
        slot.reset = Owed.Yes
        slot.resetCode = H2Code.NoError
    } else if (slot.send == Send.Done) {
        release(slot)
    }
}

// An error status came while the request content was going out: nothing more of it is sent, and what the windows held back
// is closed, once (RFC 9112 §9.5, RFC 9113 §8.1). The response goes on being read.
internal fun H2Client.stopContent(slot: Slot) {
    dropPending(slot)
    slot.send = Send.Done
    slot.stopped = Owed.Yes
}

internal fun H2Client.streamError(
    slot: Slot,
    why: H2Violation,
): Int {
    resetStream(slot, why.code, why)
    return STEP_ON
}

internal fun H2Client.resetStream(
    slot: Slot,
    code: H2Code,
    end: End,
) {
    watch.tell(Http2, Level.Warning) { link -> H2StreamReset(Where.Stream(link, slot.id.toLong()), H2Side.Us, code, end) }
    if (slot.receive != Receive.Done) endExchange(slot, end)
    dropContent(slot, end)
    slot.send = Send.Done
    slot.receive = Receive.Done
    slot.reset = Owed.Yes
    slot.resetCode = code
    if (dataSlot === slot) {
        // The rest of the frame in progress is read and dropped.
        dataSlot = NoSlot
    }
}

// The request's content leaves with its stream: what it lent and the connection did not take is its writer's again, and its writes fail
// with [end]. Told once (the slot forgets the content), and never for content that finished in order (it was forgotten at its finish).
internal fun H2Client.dropContent(
    slot: Slot,
    end: End,
) {
    val content = slot.content
    if (content === MessageContent.None) return
    slot.content = MessageContent.None
    content.gone(end)
}

// The response did not complete.
internal fun H2Client.endExchange(
    slot: Slot,
    end: End,
) = tellEnd(slot, end, Fields.Empty)

internal fun H2Client.tellEnd(
    slot: Slot,
    end: End,
    trailers: Fields,
) {
    val to = slot.events
    slot.receive = Receive.Done
    slot.events = NoEvents
    watch.tell(Http2, Level.Warning) { link -> H2StreamEnded(Where.Stream(link, slot.id.toLong()), end, slot.received.bytes) }
    slot.flow.handUpRest { to.piece(it) }
    to.ended(end, trailers)
}

// Takes the octets callers released since the last flush, and gives them to the stream still reading them.
internal fun H2Client.collectCredit() {
    val placesBefore = placesOfEnded()
    for (slot in slots) {
        if (slot.id == 0) continue
        val flow = slot.flow
        val released = flow.credit.take().inWholeBytes
        // After the credit was taken: a release that this does not see has the lane woken again.
        flow.handUpDue { slot.events.piece(it) }
        if (released == 0L) continue
        flow.held -= released
        if (slot.receive == Receive.Body && slot.reset == Owed.No) slot.consumed += released
    }
    var i = 0
    while (i < heldFlows.size) {
        val flow = heldFlows[i]
        val released = flow.credit.take().inWholeBytes
        flow.held -= released
        endedHeld -= released
        if (flow.held == 0L) {
            heldFlows[i] = heldFlows[heldFlows.size - 1]
            heldFlows.removeAt(heldFlows.size - 1)
            spareFlows.add(flow)
        } else {
            i++
        }
    }
    if (placesOfEnded() < placesBefore) placeFreed = Owed.Yes
}

// Answers that are over and not read take a stream's place for each whole window they hold: with that, what callers hold of a connection
// stays under one window more than its streams could.
private fun H2Client.placesOfEnded(): Long = endedHeld / settings.streamWindow.inWholeBytes

/** Whether every stream the connection may run at once is taken. */
internal fun H2Client.isFull(): Boolean = active + placesOfEnded() >= settings.maxConcurrentStreams || active >= link.peerMaxStreams

internal fun H2Client.endAll(end: End) {
    for (slot in slots) {
        if (slot.id == 0) continue
        if (slot.receive != Receive.Done) endExchange(slot, end)
        dropContent(slot, end)
        slot.send = Send.Done
        slot.reset = Owed.No
        release(slot)
    }
}

internal fun H2Client.release(slot: Slot) {
    if (slot.id == 0) return
    // Every way out tells the content first; one that did not is told it was lost, so a writer never waits on a stream that is gone.
    if (slot.content !== MessageContent.None) dropContent(slot, End.Lost(LossKind.Other))
    if (slot.flow.held != 0L) {
        // Pieces of this stream are still out: their flow waits for them, and the place takes a free one.
        heldFlows.add(slot.flow)
        endedHeld += slot.flow.held
        slot.flow = if (spareFlows.isEmpty()) Flow() else spareFlows.removeAt(spareFlows.size - 1)
    }
    slot.id = 0
    slot.content = MessageContent.None
    slot.events = NoEvents
    slot.request = NoRequest.head
    slot.extended = NoExtended
    dropPending(slot)
    active--
}

internal fun H2Client.freeSlot(): Slot {
    for (slot in slots) if (slot.id == 0) return slot
    // send checks active against the slots before it asks: a slot is always free here.
    throw NoFreeSlot()
}

internal fun H2Client.find(id: Int): Slot {
    for (slot in slots) if (slot.id == id) return slot
    return NoSlot
}

// §5.1, closed: a live stream whose response ended is closed to the peer's frames; one with no state is asked of the link's ring.
internal fun H2Client.closedKind(
    stream: Int,
    slot: Slot,
): Int {
    if (slot !== NoSlot) return if (slot.receive == Receive.Done && slot.reset == Owed.No) CLOSED_STREAM else CLOSED_NOT
    return link.ringKind(stream)
}

internal fun H2Client.closedFrame(
    stream: Int,
    slot: Slot,
    kind: Int,
): Int {
    if (kind == CLOSED_CONNECTION) return fail(H2Violation.Frame.StreamClosed)
    if (slot !== NoSlot) return streamError(slot, H2Violation.Frame.StreamClosed)
    return link.oweClosed(stream)
}
