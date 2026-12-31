package com.ditchoom.websocket

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.Utf8Check
import com.ditchoom.buffer.Utf8Checked
import com.ditchoom.buffer.readText
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.Value

/*
 * Text is bytes, checked once. RFC 6455 §5.6 makes a text message UTF-8 and §8.1 says an endpoint receiving invalid UTF-8 in one
 * MUST fail the connection (1007, §7.4.1). The carrier checks each piece of a text message in place, as it arrives, with the buffer
 * library's incremental validator (a character split across pieces is carried in the check's state), so by the time a piece is lent
 * its bytes are known to be well-formed and the message ends on a character boundary. A String is made only on request, by one
 * decode that does not report malformed input because there is none to report.
 */

/**
 * Bytes known to be well-formed UTF-8 (RFC 3629): the type is the proof. Made by a check ([check]) or handed up by a text message
 * the carrier checked ([WsMessage.utf8]); never by wrapping unchecked bytes. A parser that takes [Utf8Bytes] needs no check of its
 * own, and [text] decodes once with nothing to validate.
 *
 * The bytes are a view, valid for the scope that lent them.
 */
public class Utf8Bytes internal constructor(
    /** The bytes, position to limit: a view that moves nothing of the source. */
    public val bytes: ReadBuffer,
    private val proof: Utf8Checked,
) {
    /** The bytes as a String, by one decode. */
    public fun text(): String {
        // Read in place and put back where it was (a slice would hold a share of a pooled run that nobody frees). The buffer library's
        // proof says these bytes were checked: the decode neither validates nor looks for a substitute, so it is the only pass over them.
        val at = bytes.position()
        try {
            return bytes.readText(proof)
        } finally {
            bytes.position(at)
        }
    }

    override fun toString(): String = "Utf8Bytes(${bytes.remaining()} bytes)"

    public companion object {
        /** Checks [bytes] (position to limit; nothing moves): [Utf8Made.Checked] when well-formed, or where the first bad sequence starts. */
        public fun check(bytes: ReadBuffer): Utf8Made =
            when (val made = Utf8Checked.of(bytes, bytes.position(), bytes.remaining())) {
                is Utf8Check.Valid -> Utf8Made.Checked(Utf8Bytes(bytes, made.proof))
                is Utf8Check.Malformed -> Utf8Made.Malformed(made.at)
                is Utf8Check.Incomplete -> Utf8Made.Malformed(made.at)
            }
    }
}

/** What [Utf8Bytes.check] came to. */
public sealed interface Utf8Made {
    /** Well-formed: [utf8] is the proof. */
    @Value
    public class Checked(
        public val utf8: Utf8Bytes,
    ) : Utf8Made

    /** The first ill-formed sequence (or a character cut off by the end) starts [at] bytes in. */
    @Value
    public class Malformed(
        public val at: Int,
    ) : Utf8Made
}

/** Whether the carrier checked the UTF-8 of the text messages it hands up. */
public sealed interface WsTextCheck {
    /** Every text message's bytes are well-formed UTF-8 and end on a character boundary (RFC 6455 §8.1). */
    public data object Checked : WsTextCheck

    /** The application tolerated `InvalidUtf8` ([WsRequest.tolerate]): text bytes are not inspected. */
    public data object Tolerated : WsTextCheck
}

/** A text message's bytes as [Utf8Bytes] when the carrier checked them, otherwise nothing is claimed. */
public sealed interface WsTextBytes {
    /** The message is text the carrier checked. */
    @Value
    public class Checked(
        public val utf8: Utf8Bytes,
    ) : WsTextBytes

    /** A binary message, or text under a tolerated `InvalidUtf8`: the bytes carry no proof. */
    public data object Unchecked : WsTextBytes
}

/** Why a send of text was refused before it reached the carrier. */
public sealed interface WsTextRefused : WebSocketFailure {
    /** The bytes are not UTF-8: the first ill-formed sequence (or a character cut off by the end) starts [at] bytes in (RFC 6455 §5.6, §8.1). */
    @Value
    public class Malformed(
        public val at: Int,
    ) : WsTextRefused {
        override val kind: FailureKind get() = FailureKind.wrongCall

        override fun toString(): String = "Failure/WebSocket/TextRefused/Malformed(at=$at)"
    }
}
