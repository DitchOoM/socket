package com.ditchoom.socket.quic

import com.ditchoom.socket.udp.DatagramCloseReason
import com.ditchoom.socket.udp.ExperimentalDatagramApi
import kotlin.time.Duration

/**
 * All possible QUIC errors modeled as a sealed hierarchy.
 * No stringly-typed errors — every error has a concrete type.
 * Maps to RFC 9000 §20 transport error codes and application/platform errors.
 * Participates in socket-udp's open [DatagramCloseReason] so a QUIC datagram flow's
 * `Closed.reason` IS the structured close error and `reason as? QuicError` is the downcast.
 */
@OptIn(ExperimentalDatagramApi::class) // OptIn (not propagate) so QuicError use sites stay non-experimental
sealed interface QuicError : DatagramCloseReason {
    /** The error code as defined by RFC 9000, or -1 for non-transport errors. */
    val code: Long

    // Transport errors (RFC 9000 §20.1)
    data object NoError : QuicTransportError {
        override val code: Long = 0x0
    }

    /** Processing the connection threw locally; the connection was closed with INTERNAL_ERROR (code 0x1). */
    data object ProcessingFailed : QuicError {
        override val code: Long = 0x1
    }

    data class InternalError(
        val detail: String,
    ) : QuicTransportError {
        override val code: Long = 0x1
    }

    data object ConnectionRefused : QuicTransportError {
        override val code: Long = 0x2
    }

    data object FlowControlError : QuicTransportError {
        override val code: Long = 0x3
    }

    data object StreamLimitError : QuicTransportError {
        override val code: Long = 0x4
    }

    data class StreamStateError(
        val streamId: QuicStreamId,
    ) : QuicTransportError {
        override val code: Long = 0x5
    }

    data object FinalSizeError : QuicTransportError {
        override val code: Long = 0x6
    }

    data object FrameEncodingError : QuicTransportError {
        override val code: Long = 0x7
    }

    data class TransportParameterError(
        val detail: String,
    ) : QuicTransportError {
        override val code: Long = 0x8
    }

    data object ConnectionIdLimitError : QuicTransportError {
        override val code: Long = 0x9
    }

    data object ProtocolViolation : QuicTransportError {
        override val code: Long = 0xA
    }

    data object InvalidToken : QuicTransportError {
        override val code: Long = 0xB
    }

    /**
     * Transport-level APPLICATION_ERROR (RFC 9000 §20.1, code 0x0c).
     *
     * Signals an application-caused close in a context that only permits a *transport*
     * CONNECTION_CLOSE frame (type 0x1c) — typically during the handshake, before the
     * application can use a type-0x1d frame. Distinct from [ApplicationError], which carries
     * an application-protocol-defined close code sent in a type-0x1d frame.
     */
    data object TransportApplicationError : QuicTransportError {
        override val code: Long = 0xC
    }

    data class CryptoBufferExceeded(
        val detail: String,
    ) : QuicTransportError {
        override val code: Long = 0xD
    }

    data object KeyUpdateError : QuicTransportError {
        override val code: Long = 0xE
    }

    data object AeadLimitReached : QuicTransportError {
        override val code: Long = 0xF
    }

    data object NoViablePath : QuicTransportError {
        override val code: Long = 0x10
    }

    /**
     * A transport error code this library does not recognize — reserved, currently unassigned,
     * or defined by a future QUIC extension. Preserves the original wire [code] instead of
     * collapsing it to [InternalError], so the numeric value survives decoding for diagnostics
     * and forward compatibility.
     */
    data class UnknownTransport(
        override val code: Long,
    ) : QuicTransportError

    /** TLS alert mapped to QUIC crypto error (0x100 + alert code). */
    data class CryptoError(
        val tlsAlert: Int,
    ) : QuicTransportError {
        override val code: Long = 0x100L + tlsAlert
    }

    /** Application-level error (opaque code defined by the application protocol). */
    data class ApplicationError(
        val applicationCode: Long,
    ) : QuicError {
        override val code: Long = applicationCode
    }

    /** Platform-specific error that doesn't map to a QUIC transport code. */
    data class PlatformError(
        val cause: Throwable,
    ) : QuicError {
        override val code: Long = -1
    }

    /**
     * The connection closed because the idle timeout elapsed (RFC 9000 §10.1). This is a *local* event —
     * no CONNECTION_CLOSE frame is sent on the wire — so it has no transport [code] (-1). Surfaced as a
     * distinct reason so an idle close (or a stalled handshake that idle-times-out, e.g. a cross-stack
     * QUIC interop failure) reports meaningfully instead of masquerading as a clean [NoError] shutdown.
     */
    data object IdleTimeout : QuicError {
        override val code: Long = -1
    }

    /**
     * The handshake did not complete within the establishment [bound] the caller gave — the connect
     * timeout of its [com.ditchoom.socket.TransportConfig] — and this endpoint abandoned it.
     *
     * A *local* decision with no transport [code] (-1), exactly like [IdleTimeout], and kept distinct from
     * it because a different timer fired. [IdleTimeout] is QUIC's own idle timer (RFC 9000 §10.1): quiche
     * arms it on the first ack-eliciting send, so it governs a stalled handshake too, and when it is the
     * shorter of the two it is the one that ends the connection. This is the application's deadline, the
     * one that fires when the caller's bound is shorter than the idle timeout — the production-shaped
     * case, a 15s bound against the 30s default. Named so that the connection never surfaces as the
     * caller's bare `TimeoutCancellationException`: that is a `CancellationException`, which a `launch`
     * completes *cancelled* on rather than failed, so the establishment failure would reach nobody.
     */
    data class HandshakeTimeout(
        val bound: Duration,
    ) : QuicError {
        override val code: Long = -1
    }

    /**
     * The connect's establishment bound passed after [waited] before its handshake sent anything, while [held] still
     * held it: no packet left for the peer. A *local* decision with no transport [code] (-1), kept distinct from
     * [HandshakeTimeout], where the handshake was sent and ran out of time.
     */
    data class NeverSent(
        val waited: Duration,
        val held: QuicPreSendHold,
    ) : QuicError {
        override val code: Long = -1
    }

    /**
     * The server this connection belonged to stopped before the connection's CONNECTION_CLOSE was handed to the
     * network: a thread inside the connection still held it when the server's shutdown bound passed.
     *
     * A *local* decision with no transport [code] (-1), like [IdleTimeout]. The peer may never receive a close, so
     * it learns of the end only from its own idle timeout; a connection that reports this is the one to look at
     * when a client sees an idle timeout right after its server stopped.
     */
    data object ServerStoppedBeforeCloseSent : QuicError {
        override val code: Long = -1
    }

    /**
     * The QUIC stack refused to produce an outgoing packet for a reason no later attempt cures, so this
     * endpoint closed the connection rather than let it fall silent.
     *
     * [backendCode] is the stack's own raw return, kept as it was given — for quiche, a `quiche_error`
     * value such as `-6` (`QUICHE_ERR_INVALID_STATE`). It is the one fact that says *which* internal
     * state went wrong, and folding it into [InternalError]'s free-form detail would leave it to be
     * parsed back out of a string.
     *
     * Before this existed, such a refusal was read as "nothing to send": the connection stopped
     * sending anything — ACKs included — and surfaced only as an [IdleTimeout] long after the cause.
     *
     * Sent on the wire as INTERNAL_ERROR (RFC 9000 §20.1, code 0x1), which is what it is from the
     * peer's side, so [code] is 0x1.
     */
    data class SendRejected(
        val backendCode: Int,
    ) : QuicError {
        override val code: Long = 0x1
    }

    /**
     * Human-readable one-line description including the numeric wire [code] in hex — for log/exception
     * messages. The structured value stays the sealed type; this is only its rendering (e.g.
     * `ProtocolViolation (0xa)`, `ApplicationError(applicationCode=256) (0x100)`).
     */
    fun describe(): String = "$this (0x${code.toString(16)})"

    companion object {
        fun fromTransportCode(code: Long): QuicTransportError =
            when (code) {
                0x0L -> NoError
                0x1L -> InternalError("transport error 0x1")
                0x2L -> ConnectionRefused
                0x3L -> FlowControlError
                0x4L -> StreamLimitError
                0x5L -> StreamStateError(QuicStreamId(0))
                0x6L -> FinalSizeError
                0x7L -> FrameEncodingError
                0x8L -> TransportParameterError("transport error 0x8")
                0x9L -> ConnectionIdLimitError
                0xAL -> ProtocolViolation
                0xBL -> InvalidToken
                0xCL -> TransportApplicationError
                0xDL -> CryptoBufferExceeded("transport error 0xD")
                0xEL -> KeyUpdateError
                0xFL -> AeadLimitReached
                0x10L -> NoViablePath
                in 0x100L..0x1FFL -> CryptoError((code - 0x100L).toInt())
                else -> UnknownTransport(code)
            }
    }
}

/**
 * An error a transport CONNECTION_CLOSE (type 0x1c) can carry: a code from RFC 9000 §20.1, a TLS alert, or a code this
 * library does not name. Never a [QuicError.ApplicationError], which travels in a type-0x1d frame.
 */
@OptIn(ExperimentalDatagramApi::class)
sealed interface QuicTransportError : QuicError
