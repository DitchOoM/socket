package com.ditchoom.http.h3.webtransport

import com.ditchoom.outcome.Value

/** Why a WebTransport session ended: the application error [code] and human-readable [reason]. */
@Value
internal class WebTransportCloseInfo(
    val code: Int = 0,
    val reason: String = "",
)

/**
 * The outcome of parsing one RFC 9297 capsule off the CONNECT/Capsule byte-stream — the pure,
 * side-effect-free result [WebTransportWire.nextCapsule] returns so the framing is unit-testable and
 * fuzzable independently of the session dispatch it drives (see `WebTransportCapsuleFuzzer`).
 */
internal sealed interface CapsuleParse {
    /** Fewer than one whole capsule is buffered yet — the caller should read more stream bytes. */
    object NeedMore : CapsuleParse

    /** A WT_CLOSE_SESSION capsule: the peer's application close code + reason. */
    data class Close(
        val info: WebTransportCloseInfo,
    ) : CapsuleParse

    /** A WT_DRAIN_SESSION capsule (no value). */
    object Drain : CapsuleParse

    /** A whole session flow-control capsule of [type] was consumed and ignored: flow control is not negotiated (draft-17 §5.1). */
    data class FlowControlSkipped(
        val type: Long,
    ) : CapsuleParse

    /** A whole capsule of some other/unknown type was consumed and skipped (its length honoured). */
    object Skipped : CapsuleParse
}
