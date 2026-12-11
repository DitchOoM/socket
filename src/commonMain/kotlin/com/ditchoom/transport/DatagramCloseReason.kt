package com.ditchoom.transport

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.udp.DatagramReadResult
import kotlin.jvm.JvmInline

/**
 * Why a datagram source stopped producing — the typed, non-null [DatagramReadResult.Closed.reason].
 *
 * **Deliberately an open interface, not sealed:** downstream transports participate by supertyping —
 * e.g. `:quic` declares `sealed interface QuicError : DatagramCloseReason`, so a QUIC datagram
 * flow's close reason IS the connection's structured close error and `reason as? QuicError` is the
 * downcast. This module never needs to know the downstream taxonomy; it only ships the two generic
 * arms every raw-socket implementation needs.
 */
@ExperimentalDatagramApi
interface DatagramCloseReason {
    /**
     * Orderly shutdown: the endpoint was closed by its owner or drained after a local close.
     * Carries no error. The default reason — a bare `Closed()` means exactly this.
     */
    @ExperimentalDatagramApi
    object Normal : DatagramCloseReason {
        override fun toString(): String = "Normal"
    }

    /**
     * The OS reported a terminal error identified by a raw platform code — e.g. a negative errno
     * from `recvfrom`, or an io_uring CQE `res` (-EBADF / -ECANCELED). Terminal path, once per
     * socket, so the allocation is irrelevant.
     */
    @ExperimentalDatagramApi
    class OsError(
        val code: Int,
    ) : DatagramCloseReason {
        override fun equals(other: Any?): Boolean = other is OsError && other.code == code

        override fun hashCode(): Int = code

        override fun toString(): String = "OsError(code=$code)"
    }
}
