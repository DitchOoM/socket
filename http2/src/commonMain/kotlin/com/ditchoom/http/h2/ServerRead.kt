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
import com.ditchoom.http.BodyFit
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.FieldList
import com.ditchoom.http.InternalHttpApi
import com.ditchoom.http.InvalidSyntax
import com.ditchoom.http.Method
import com.ditchoom.http.Pseudo
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.TargetForm
import com.ditchoom.http.h2.H2Link.Companion.CLOSED_NOT
import com.ditchoom.http.h2.H2Link.Companion.STEP_ON
import com.ditchoom.http.h2.H2Wire.END_STREAM
import com.ditchoom.http.targetOf
import com.ditchoom.http.tell
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.Inlet
import com.ditchoom.sansio.Level
import com.ditchoom.sansio.Where

// The server's reading of requests: header blocks to request heads and trailers, DATA to pieces (RFC 9113 §8.1, §8.3.1, §6.1).

// A HEADERS frame for [stream] began: what a stream with no live request makes of it (§5.1). The block is decoded all the same.
internal fun H2Server.startHeaders(stream: Int): Int {
    val slot = find(stream)
    if (slot !== NoServerSlot) {
        val closed = closedKind(stream, slot)
        return if (closed != CLOSED_NOT) closedFrame(stream, slot, closed) else STEP_ON
    }
    // A new stream: its id is above every one the client opened (§5.1.1).
    if (stream > highest) return STEP_ON
    val ring = link.ringKind(stream)
    if (ring != CLOSED_NOT) return closedFrame(stream, NoServerSlot, ring)
    // A stream this side reset: the client's block was in flight (§5.1). Any other id is one the client has already passed.
    if (wasReset(stream)) return STEP_ON
    return fail(H2Violation.Frame.StreamIdOrder)
}

// A whole header block for [stream]: decoded always (the table must follow the encoder), delivered when it is live.
internal fun H2Server.onBlock(
    b: ReadBuffer,
    from: Int,
    to: Int,
    stream: Int,
    flags: Int,
): Int {
    val slot = find(stream)
    val live = slot !== NoServerSlot && slot.receive == Receive.Body && slot.reset == Owed.No
    val decoded = link.decoder.decode(b, from, to, if (live) HpackDecoder.TRAILERS else HpackDecoder.REQUEST)
    if (decoded == HpackDecoder.OVERRUN) return link.overrun()
    if (decoded == HpackDecoder.TOO_LARGE) return tooLarge(slot, live, stream, flags)
    if (decoded != HpackDecoder.OK) return link.fail(Rule.violations[decoded])
    if (live) return onTrailers(slot, flags)
    // A block on a stream already answered, finished or reset: decoded for the table, nothing more.
    if (slot !== NoServerSlot || stream <= highest) return link.unwantedBlock(UNWANTED_BLOCK)
    return admit(stream, flags)
}

// A section over the list size, decoded and dropped so the table kept step (RFC 9113 §4.3): a request's head is answered 431 on its stream
// and the connection runs on (§10.5.1, RFC 6585); trailers end their request with a stream error.
internal fun H2Server.tooLarge(
    slot: ServerSlot,
    live: Boolean,
    stream: Int,
    flags: Int,
): Int {
    link.tripped(H2Flood.HeaderList, link.decoder.listBytes, link.decoder.listBound)
    if (live) return streamError(slot, H2Violation.Frame.HeaderBlockTooLarge)
    // A block on a stream already answered, finished or reset: dropped, as any block there.
    if (slot !== NoServerSlot || stream <= highest) return link.unwantedBlock(UNWANTED_BLOCK)
    highest = stream
    // The client was told (the last GOAWAY): this stream is above what was taken, and it retries it elsewhere (§6.8). What it sends on it
    // in the meantime (its DATA, its trailers) is ignored.
    if (link.goodbye == Goodbye.Final) {
        noteReset(stream)
        return link.unwantedBlock(UNWANTED_REQUEST)
    }
    if (owedLargeCount == H2Server.OWED_RESETS) {
        link.tripped(H2Flood.ResetsOwed, owedLargeCount.toLong(), H2Server.OWED_RESETS.toLong())
        return link.fail(H2Violation.Message.TooManyRefused)
    }
    val step = link.chargeReset(H2Flood.MadeYouReset, H2Violation.Abuse.MadeYouReset)
    if (step != STEP_ON) return step
    val ended = flags and END_STREAM != 0
    owedLarge[owedLargeCount++] = if (ended) stream else -stream
    // The request never had a handler: its frames in flight are dropped (a reset stream's), or, ended, are a closed stream's.
    if (ended) link.notePeerClosed(stream, reset = false) else noteReset(stream)
    return STEP_ON
}

// The trailers of a request in flight (§8.1): they end it.
internal fun H2Server.onTrailers(
    slot: ServerSlot,
    flags: Int,
): Int {
    if (flags and END_STREAM == 0) return streamError(slot, H2Violation.Message.UnexpectedHeaders)
    if (link.decoder.malformed != HpackDecoder.NO_RULE) return streamError(slot, Rule.violations[link.decoder.malformed])
    if (slot.expected.fitAtEnd(slot.received) != BodyFit.Fits) return streamError(slot, H2Violation.Message.ContentLength)
    completeRequest(slot, link.decoder.fields)
    return STEP_ON
}

// A request opens stream [stream]: refused when the table is full or the head is malformed (§5.1.2, §8.1.1), else a handler's.
internal fun H2Server.admit(
    stream: Int,
    flags: Int,
): Int {
    highest = stream
    // The client was told (the last GOAWAY): this stream is above what was taken, and it retries it elsewhere (§6.8). What it sends on it
    // in the meantime (its DATA, its trailers) is ignored.
    if (link.goodbye == Goodbye.Final) {
        noteReset(stream)
        return link.unwantedBlock(UNWANTED_REQUEST)
    }
    val decoder = link.decoder
    if (decoder.malformed != HpackDecoder.NO_RULE) return refuse(stream, Rule.violations[decoder.malformed])
    if (decoder.hasPseudo(Pseudo.Protocol) && settings.extendedConnect != ExtendedConnectUse.On) {
        return refuse(stream, H2Violation.Message.MalformedFields)
    }
    val declared = decoder.contentLength()
    val endStream = flags and END_STREAM != 0
    if (declared.isInvalid || (endStream && declared.fitAtEnd(0) != BodyFit.Fits)) return refuse(stream, H2Violation.Message.ContentLength)
    if (!view.settleAuthority()) return refuse(stream, H2Violation.Message.MalformedHost)
    if (view.kind !== RequestKind.Plain && !connectTargetOk()) return refuse(stream, H2Violation.Message.MalformedHost)
    if (active >= slots.size) {
        val step = link.unwantedBlock(UNWANTED_REQUEST)
        return if (step == STEP_ON) refuseForRoom(stream) else step
    }
    val slot = freeSlot()
    slot.id = stream
    slot.send = Send.Head
    slot.receive = Receive.Body
    slot.tunnel = if (view.kind == RequestKind.Plain) Owed.No else Owed.Yes
    slot.reset = Owed.No
    slot.events = NoRequestEvents
    slot.contentEnded = Owed.No
    slot.answered = Owed.No
    slot.interimOwed = Owed.No
    slot.sendWindow = link.peerInitialWindow
    slot.receiveWindow =
        if (link.ourAcked == Owed.Yes) {
            settings.protocol.streamWindow.inWholeBytes
        } else {
            maxOf(settings.protocol.streamWindow.toIntClamped(), H2Settings.DEFAULT_WINDOW).toLong()
        }
    slot.consumed = 0
    slot.flow.connection = ConnCredit.OnRelease
    slot.expected = declared
    slot.received = 0
    slot.offered = 0
    slot.hasPending = Owed.No
    slot.noContent = if (view.method == Method.Head) Owed.Yes else Owed.No
    slot.stalledAt = NOT_STALLED
    slot.heldAt = NOT_STALLED
    slot.starved = Owed.No
    slot.handler = Handler.Running
    slot.retired = Owed.No
    active++
    lastHandled = stream
    watch.tell(Http2, Level.Info) { link ->
        // The head is made only to name the target, and goes back as soon as it is named.
        val head = view.toHead(factory)
        try {
            H2StreamOpened(Where.Stream(link, stream.toLong()), targetOf(head))
        } finally {
            val kept = head.fields
            if (kept is FieldList) kept.release()
        }
    }
    slot.events = requests.request(view, H2Stream(stream))
    // The handler may have answered with a reset (a refusal, say) inside the call: the stream ended there.
    if (slot.id != stream || slot.reset == Owed.Yes) return STEP_ON
    if (endStream) completeRequest(slot, Fields.Empty)
    return STEP_ON
}

// RFC 9113 §8.5: a plain CONNECT names `host:port` in `:authority`, which is a request target of the authority form.
private fun H2Server.connectTargetOk(): Boolean =
    try {
        TargetForm.of(Method.Connect, RequestTarget(view.tunnelAuthority())) == TargetForm.Authority
    } catch (_: InvalidSyntax) {
        false
    }

internal fun H2Server.beginData(
    stream: Int,
    length: Int,
    padded: Boolean,
    pad: Int,
): Int {
    val slot = find(stream)
    var target: ServerSlot = NoServerSlot
    val closed = closedKind(stream, slot)
    if (slot !== NoServerSlot && slot.receive == Receive.Body && slot.reset == Owed.No) {
        if (length > slot.receiveWindow) {
            link.connConsumed += length
            streamError(slot, H2Violation.Flow.WindowExceeded)
        } else {
            slot.receiveWindow -= length
            target = slot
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
    if (target !== NoServerSlot && padded) {
        // The pad-length octet and the padding are never handed up: credit them now.
        link.connConsumed += 1 + pad
        target.consumed += 1 + pad
    }
    dataSlot = target
    return STEP_ON
}

// [n] octets of the frame's content: handed up as kept pieces, or dropped (credited already: when the frame began, or when its
// stream was reset).
internal fun H2Server.readData(
    input: Inlet,
    n: Int,
): Int {
    val b = input.bytes
    val slot = dataSlot
    if (slot !== NoServerSlot && slot.receive == Receive.Body && slot.reset == Owed.No) {
        slot.received += n
        if (slot.expected.fitAfter(slot.received) == BodyFit.Exceeds) {
            b.position(b.position() + n)
            link.connConsumed += n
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

internal fun H2Server.endData(flags: Int): Int {
    val slot = dataSlot
    dataSlot = NoServerSlot
    // The client's window is used up: whoever holds all of it may wait for just these.
    if (slot.receiveWindow == 0L) slot.flow.handUpRest { slot.events.piece(it) }
    if (flags and END_STREAM != 0 && slot !== NoServerSlot && slot.receive == Receive.Body && slot.reset == Owed.No) {
        if (slot.expected.fitAtEnd(slot.received) != BodyFit.Fits) {
            streamError(slot, H2Violation.Message.ContentLength)
            return STEP_ON
        }
        completeRequest(slot, Fields.Empty)
    }
    return STEP_ON
}
