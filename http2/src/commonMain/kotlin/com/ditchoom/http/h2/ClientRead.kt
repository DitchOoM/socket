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

private const val BAD_LENGTH = -2L

private val CONTENT_LENGTH = FieldNames.idOf(FieldNames.ContentLength)

/** The client's reading of a response: header blocks to heads and trailers, DATA to pieces (RFC 9113 §8.1, §8.3.2, §6.1). */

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
    if (slot === NoSlot || slot.receive == Receive.Done) return STEP_ON
    val endStream = flags and END_STREAM != 0
    if (link.decoder.malformed != HpackDecoder.NO_RULE) return streamError(slot, Rule.violations[link.decoder.malformed])
    if (slot.receive == Receive.Body) {
        if (!endStream) return streamError(slot, H2Violation.Message.UnexpectedHeaders)
        if (slot.expected >= 0 && slot.expected != slot.received) return streamError(slot, H2Violation.Message.ContentLength)
        completeResponse(slot, link.decoder.fields)
        return STEP_ON
    }
    val code = link.decoder.status
    if (code == HpackDecoder.INVALID_STATUS) return streamError(slot, H2Violation.Message.MalformedStatus)
    if (code < 200) {
        if (endStream) return streamError(slot, H2Violation.Message.MalformedStatus)
        slot.events.head(head)
        return STEP_ON
    }
    val expected = expectedLength()
    if (expected == BAD_LENGTH) return streamError(slot, H2Violation.Message.ContentLength)
    if (code == 204 || code == 304) slot.noContent = Owed.Yes
    slot.expected = if (slot.noContent == Owed.Yes) 0 else expected
    watch.tell(Http2, Level.Info) { link -> H2StreamAnswered(Where.Stream(link, slot.id.toLong()), code) }
    slot.events.head(head)
    if (slot.reset == Owed.Yes || slot.receive == Receive.Done) return STEP_ON
    if (endStream) {
        if (slot.expected > 0) return streamError(slot, H2Violation.Message.ContentLength)
        completeResponse(slot, Fields.Empty)
    } else {
        slot.receive = Receive.Body
    }
    return STEP_ON
}

// The Content-Length of the head just decoded: -1 when absent, BAD_LENGTH when invalid or contradictory.
internal fun H2Client.expectedLength(): Long {
    val f = link.decoder.fields
    var length = -1L
    for (i in 0 until f.size) {
        if (f.id(i) != CONTENT_LENGTH) continue
        val one = ContentLength.read(f.arena, f.valueStart(i), f.valueEnd(i)).fold({ it }, { BAD_LENGTH })
        if (one == BAD_LENGTH || (length >= 0 && one != length)) return BAD_LENGTH
        length = one
    }
    return length
}

internal fun H2Client.beginData(
    stream: Int,
    length: Int,
    padded: Boolean,
    pad: Int,
): Int {
    val slot = find(stream)
    var target: Slot = NoSlot
    val closed = closedKind(stream, slot)
    if (slot !== NoSlot && slot.receive != Receive.Done && slot.reset == Owed.No) {
        when {
            slot.receive == Receive.Head -> {
                link.connConsumed += length
                streamError(slot, H2Violation.Message.UnexpectedData)
            }
            length > slot.receiveWindow -> {
                link.connConsumed += length
                streamError(slot, H2Violation.Flow.WindowExceeded)
            }
            else -> {
                slot.receiveWindow -= length
                target = slot
            }
        }
    } else {
        // A closed stream's DATA still spends the connection's window: credit it back as it is read (§6.9). That holds for a
        // stream this side reset too (§5.1: frames in flight when it did are ignored), which is why only the streams the
        // peer ended are answered below.
        link.connConsumed += length
        if (closed != CLOSED_NOT) {
            val step = closedFrame(stream, slot, closed)
            if (step != STEP_ON) return step
        }
    }
    if (target !== NoSlot && padded) {
        // The pad-length octet and the padding are never handed up: credit them now.
        link.connConsumed += 1 + pad
        target.consumed += 1 + pad
    }
    dataSlot = target
    return STEP_ON
}

// [n] octets of the frame's content: handed up as a kept piece, or dropped (credited already: when the frame began, or when its
// stream was reset).
internal fun H2Client.readData(
    input: Inlet,
    n: Int,
): Int {
    val b = input.bytes
    val slot = dataSlot
    if (slot !== NoSlot && slot.receive == Receive.Body && slot.reset == Owed.No) {
        slot.received += n
        if (slot.expected >= 0 && slot.received > slot.expected) {
            b.position(b.position() + n)
            link.connConsumed += n
            link.dataLeft -= n
            streamError(slot, H2Violation.Message.ContentLength)
            return H2Link.DATA_STOPPED
        }
        slot.flow.held += n
        slot.events.piece(input.keep(n, slot.flow.credit))
    } else {
        b.position(b.position() + n)
    }
    return H2Link.DATA_TAKEN
}

internal fun H2Client.endData(flags: Int): Int {
    val slot = dataSlot
    dataSlot = NoSlot
    if (flags and END_STREAM != 0 && slot !== NoSlot && slot.receive == Receive.Body && slot.reset == Owed.No) {
        if (slot.expected >= 0 && slot.expected != slot.received) {
            streamError(slot, H2Violation.Message.ContentLength)
            return STEP_ON
        }
        completeResponse(slot, Fields.Empty)
    }
    return STEP_ON
}
