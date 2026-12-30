@file:OptIn(
    com.ditchoom.buffer.InternalBufferApi::class,
    InternalHttpApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
    com.ditchoom.sansio.InternalSansIoApi::class,
    ExperimentalHttpApi::class,
)

package com.ditchoom.http.h2

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.http.BodyBound
import com.ditchoom.http.BodyFit
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.InternalHttpApi
import com.ditchoom.http.h2.H2Link.Companion.CLOSED_NOT
import com.ditchoom.http.h2.H2Link.Companion.STEP_ON
import com.ditchoom.http.h2.H2Wire.END_STREAM
import com.ditchoom.http.stopsRequestContent
import com.ditchoom.http.tell
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.Inlet
import com.ditchoom.sansio.Level
import com.ditchoom.sansio.Where

// The client's reading of a response: header blocks to heads and trailers, DATA to pieces (RFC 9113 §8.1, §8.3.2, §6.1).

// A whole header block for [stream]: decoded always (the table must follow the encoder), delivered when it is live.
internal fun H2Client.onBlock(
    b: ReadBuffer,
    from: Int,
    to: Int,
    stream: Int,
    flags: Int,
): Int {
    val slot = find(stream)
    val kind = if (slot !== NoSlot && slot.receive == Receive.Body) HpackDecoder.TRAILERS else HpackDecoder.RESPONSE
    val decoded = link.decoder.decode(b, from, to, kind)
    if (decoded == HpackDecoder.OVERRUN) {
        return link.overrun()
    }
    if (decoded != HpackDecoder.OK) return link.fail(Rule.violations[decoded])
    if (slot === NoSlot || slot.receive == Receive.Done) return link.unwantedBlock(UNWANTED_BLOCK)
    val endStream = flags and END_STREAM != 0
    if (link.decoder.malformed != HpackDecoder.NO_RULE) return streamError(slot, Rule.violations[link.decoder.malformed])
    if (slot.receive == Receive.Body) {
        if (!endStream) return streamError(slot, H2Violation.Message.UnexpectedHeaders)
        if (slot.expected.fitAtEnd(slot.received) != BodyFit.Fits) return streamError(slot, H2Violation.Message.ContentLength)
        completeResponse(slot, link.decoder.fields)
        return STEP_ON
    }
    val code = link.decoder.status
    if (code == HpackDecoder.INVALID_STATUS) return streamError(slot, H2Violation.Message.MalformedStatus)
    if (code < 200) {
        if (endStream) return streamError(slot, H2Violation.Message.MalformedStatus)
        slot.events.head(head)
        return link.unwantedBlock(UNWANTED_BLOCK)
    }
    val expected = expectedLength()
    if (expected.isInvalid) return streamError(slot, H2Violation.Message.ContentLength)
    if (code == 204 || code == 304) slot.noContent = Owed.Yes
    slot.expected = if (slot.noContent == Owed.Yes) BodyBound.exactly(0) else expected
    watch.tell(Http2, Level.Info) { link -> H2StreamAnswered(Where.Stream(link, slot.id.toLong()), code) }
    slot.events.head(head)
    if (slot.reset == Owed.Yes || slot.receive == Receive.Done) return STEP_ON
    // A tunnel's refusal is the caller's to let go of (it resets its open half with CANCEL): only a request's content is stopped here.
    if (slot.extended === NoExtended && slot.send != Send.Done && stopsRequestContent(code)) stopContent(slot)
    if (endStream) {
        if (slot.expected.fitAtEnd(0) != BodyFit.Fits) return streamError(slot, H2Violation.Message.ContentLength)
        completeResponse(slot, Fields.Empty)
    } else {
        slot.receive = Receive.Body
    }
    return STEP_ON
}

// The Content-Length of the head just decoded: BodyBound.None when absent, Invalid when invalid or contradictory.
internal fun H2Client.expectedLength(): BodyBound = link.decoder.contentLength()

internal fun H2Client.beginData(
    stream: Int,
    length: Int,
    padded: Boolean,
    pad: Int,
): Int {
    // The connection's credit for the frame, padding included: here, once, whatever becomes of its stream ([H2Link.connConsumed]).
    link.connConsumed += length
    val slot = find(stream)
    var target: Slot = NoSlot
    val closed = closedKind(stream, slot)
    if (slot !== NoSlot && slot.receive != Receive.Done && slot.reset == Owed.No) {
        when {
            slot.receive == Receive.Head -> streamError(slot, H2Violation.Message.UnexpectedData)
            length > slot.receiveWindow -> streamError(slot, H2Violation.Flow.WindowExceeded)
            else -> {
                slot.receiveWindow -= length
                target = slot
            }
        }
    } else {
        // Frames in flight when this side reset a stream are ignored (§5.1): only the streams the peer ended are answered.
        if (closed != CLOSED_NOT) {
            val step = closedFrame(stream, slot, closed)
            if (step != STEP_ON) return step
        }
    }
    if (target !== NoSlot && padded) {
        // The pad-length octet and the padding are never handed up: the stream's credit for them is owed now.
        target.consumed += 1 + pad
    }
    dataSlot = target
    return STEP_ON
}

// [n] octets of the frame's content: handed up as a kept piece, whose release credits the stream, or dropped.
internal fun H2Client.readData(
    input: Inlet,
    n: Int,
): Int {
    val b = input.bytes
    val slot = dataSlot
    if (slot !== NoSlot && slot.receive == Receive.Body && slot.reset == Owed.No) {
        slot.received += n
        if (slot.expected.fitAfter(slot.received) == BodyFit.Exceeds) {
            b.position(b.position() + n)
            streamError(slot, H2Violation.Message.ContentLength)
            return H2Link.DATA_STOPPED
        }
        val flow = slot.flow
        flow.handUp(input, n, offers) { slot.events.piece(it) }
        // Reset by whoever took a piece: the exchange was told its end, and what came after goes back.
        if (slot.reset == Owed.Yes) flow.handUpRest { it.close() }
    } else {
        b.position(b.position() + n)
    }
    return H2Link.DATA_TAKEN
}

internal fun H2Client.endData(flags: Int): Int {
    val slot = dataSlot
    dataSlot = NoSlot
    // The server's window is used up: whoever holds all of it may wait for just these.
    if (slot.receiveWindow == 0L) slot.flow.handUpRest { slot.events.piece(it) }
    if (flags and END_STREAM != 0 && slot !== NoSlot && slot.receive == Receive.Body && slot.reset == Owed.No) {
        if (slot.expected.fitAtEnd(slot.received) != BodyFit.Fits) {
            streamError(slot, H2Violation.Message.ContentLength)
            return STEP_ON
        }
        completeResponse(slot, Fields.Empty)
    }
    return STEP_ON
}
