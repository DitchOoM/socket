package com.ditchoom.io

import com.ditchoom.outcome.EndCode

/**
 * A carrier's code space for resetting and stopping one stream: QUIC's application error code, WebTransport's, HTTP/2's. The
 * type parameter of [ResettableSendStream] and [StoppableReceiveStream] (HTTP/2's code resets a whole stream, so its reset is not through them), so a code of one carrier never reaches another's stream.
 *
 * A protocol author or a test kit on top of this library implements this interface (each carrier has its own code space), so it is open to implementers with no opt-in; a member added later has a default body.
 */
@ExperimentalIoApi
interface StreamCode {
    /** The code as the other side's read or write fails with it: `End.PeerReset(end)`. */
    val end: EndCode
}

/**
 * The code space of a carrier whose single-stream reset carries no code (an SCTP data channel's stream reset, RFC 6525
 * section 4.1). TCP does not use it: TCP has no single-direction reset at all, so its halves are plain [SendStream] and
 * [ReceiveStream].
 */
@ExperimentalIoApi
data object NoCode : StreamCode {
    override val end: EndCode get() = EndCode.None
}
