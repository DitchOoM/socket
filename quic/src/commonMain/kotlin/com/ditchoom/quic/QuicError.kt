package com.ditchoom.quic

import com.ditchoom.outcome.Value

/**
 * All possible QUIC errors modeled as a sealed hierarchy.
 * No stringly-typed errors — every error has a concrete type.
 * Maps to RFC 9000 §20 transport error codes and application/platform errors.
 * An end by a side carries it: `End.PeerClosed` and `End.WeClosed` with a [QuicErrorCode], for streams and datagrams alike.
 */
sealed interface QuicError {
    /** The error code as defined by RFC 9000 section 20, an application's own, or -1 for [PlatformError], which has none. */
    val code: Long

    // Transport errors (RFC 9000 §20.1)
    data object NoError : QuicTransportError {
        override val code: Long = 0x0
    }

    /** Processing the connection threw locally; the connection was closed with INTERNAL_ERROR (code 0x1). */
    data object ProcessingFailed : QuicError {
        override val code: Long = 0x1
    }

    data object InternalError : QuicTransportError {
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

    @Value
    class StreamStateError(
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

    data object TransportParameterError : QuicTransportError {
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

    data object CryptoBufferExceeded : QuicTransportError {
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
     * and forward compatibility. Throws an [IllegalArgumentException] for a [code] no QUIC frame can carry: a code is `0..2^62-1`.
     */
    @Value
    class UnknownTransport(
        override val code: Long,
    ) : QuicTransportError {
        init {
            checkCarriable(code)
        }
    }

    /** TLS alert mapped to QUIC crypto error (0x100 + alert code). Throws an [IllegalArgumentException] for a number that leaves no code, under -256. */
    @Value
    class CryptoError(
        val tlsAlert: Int,
    ) : QuicTransportError {
        override val code: Long = 0x100L + tlsAlert

        init {
            checkCarriable(code)
        }
    }

    /**
     * Application-level error (opaque code defined by the application protocol). Throws an [IllegalArgumentException] for a code no QUIC
     * frame can carry: a code is `0..2^62-1`, as [QuicAppErrorCode]'s is.
     */
    @Value
    class ApplicationError(
        val applicationCode: Long,
    ) : QuicError {
        override val code: Long = applicationCode

        init {
            checkCarriable(code)
        }
    }

    /** Platform-specific error that has no QUIC code: a connection aborted with it tells its peer [InternalError]. */
    @Value
    class PlatformError(
        val cause: Throwable,
    ) : QuicError {
        override val code: Long = -1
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
                0x1L -> InternalError
                0x2L -> ConnectionRefused
                0x3L -> FlowControlError
                0x4L -> StreamLimitError
                0x5L -> StreamStateError(QuicStreamId(0))
                0x6L -> FinalSizeError
                0x7L -> FrameEncodingError
                0x8L -> TransportParameterError
                0x9L -> ConnectionIdLimitError
                0xAL -> ProtocolViolation
                0xBL -> InvalidToken
                0xCL -> TransportApplicationError
                0xDL -> CryptoBufferExceeded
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
sealed interface QuicTransportError : QuicError

/** An error whose code goes into a frame has one that fits there (RFC 9000 section 16). */
private fun checkCarriable(code: Long) {
    if (code !in 0..QuicAppErrorCode.MAX_VARINT) throw QuicVarIntOutOfRange(code)
}
