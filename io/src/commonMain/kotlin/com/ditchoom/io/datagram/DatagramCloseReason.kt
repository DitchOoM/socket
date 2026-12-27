package com.ditchoom.io.datagram

import com.ditchoom.io.ExperimentalIoApi

/**
 * Why a datagram source stopped producing — the typed, non-null `DatagramReadResult.Closed.reason`.
 *
 * **Deliberately an open interface, not sealed:** downstream transports participate by supertyping —
 * e.g. `:quic` declares `sealed interface QuicError : DatagramCloseReason`, so a QUIC datagram
 * flow's close reason IS the connection's structured close error and `reason as? QuicError` is the
 * downcast. This module never needs to know the downstream taxonomy; it only ships the generic
 * arms every raw-socket implementation needs.
 *
 * A protocol author or a test kit on top of this library implements this interface (downstream transports supertype it), so it is open to implementers with no opt-in; a member added later has a default body.
 */
@ExperimentalIoApi
interface DatagramCloseReason {
    /**
     * Orderly shutdown: the endpoint was closed by its owner or drained after a local close.
     * Carries no error. The default reason — a bare `Closed()` means exactly this.
     */
    @ExperimentalIoApi
    object Normal : DatagramCloseReason {
        override fun toString(): String = "Normal"
    }

    /**
     * The system took the socket back from its process (iOS does it to an app it suspended, Android when the socket's network is
     * gone): every read and send on it fails from then on, so it does not come back. The owner opens a new socket.
     */
    @ExperimentalIoApi
    object TakenBySystem : DatagramCloseReason {
        override fun toString(): String = "TakenBySystem"
    }

    /**
     * The OS reported a terminal error identified by a raw platform code — e.g. a negative errno
     * from `recvfrom`, or an io_uring CQE `res` (-EBADF / -ECANCELED). Terminal path, once per
     * socket, so the allocation is irrelevant.
     */
    @ExperimentalIoApi
    class OsError(
        val code: Int,
    ) : DatagramCloseReason {
        override fun equals(other: Any?): Boolean = other is OsError && other.code == code

        override fun hashCode(): Int = code

        override fun toString(): String = "OsError(code=$code)"
    }
}
