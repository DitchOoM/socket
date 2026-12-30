package com.ditchoom.udp

import com.ditchoom.io.datagram.DatagramSendError
import com.ditchoom.io.datagram.ERRNO_NOT_SURFACED
import com.ditchoom.outcome.Value
import com.ditchoom.transport.InternalSocketApi

/**
 * Why [UdpSocket.connect] could not produce a connected channel — the socket could not be created,
 * the requested local endpoint could not be bound, or the 4-tuple could not be fixed — as a sealed
 * value carried by [UdpConnectException], on every backend.
 *
 * The connect-side counterpart of [DatagramSendError]. A caller that needs to tell "no descriptor
 * left" from "that 4-tuple is taken" (a route probe does) can only do so if every backend constructs
 * the same sealed reason, so no backend may report a refused connect as a message-only exception with
 * the errno discarded.
 *
 * ## Parity across the five backends
 *
 * Every member is reachable from the POSIX backends, which always have an `errno`. Where a backend
 * reduces the errno to a type or a phrase before this library sees it, the member is still the
 * contract and [errno][ERRNO_NOT_SURFACED] is what the number carries:
 *
 * - **Linux**: `socket(2)` / `bind(2)` / `connect(2)` each set `errno`; it is classified
 *   at the call, never discarded.
 * - **JVM / Android**: `BindException` (`EADDRINUSE` from either the bind or the connect — the JDK
 *   raises the same type for both, which is why [AddressInUse] does not say which), the JDK's typed
 *   unreachable exception, and the phrases the untyped `SocketException` carries. Each phrase renders
 *   one errno, so the member carries the host's number for it (a `WSAE*` code on Windows).
 * - **Apple (Network.framework)**: the connection's terminal `failed` state, reported in NW's own
 *   `(domain, code)` namespace as [PlatformError] — a POSIX-domain error carries the errno as its
 *   code — or [SocketUnavailable] when NW would not create the connection at all.
 * - **Node**: the `error` event's `code` name; [Transport] when it is none of the recognised names.
 *
 * [OsError] is never constructed on JVM/Android or Node (an unrecognised phrase or name has no
 * number to give; their raw member is [Transport]); [PlatformError] only on Apple; [Transport] never
 * on the POSIX backends.
 *
 * An engine's own words: an app reads the [com.ditchoom.transport.TransportFailure] of [com.ditchoom.transport.NotOpened].
 */
@InternalSocketApi
sealed interface UdpConnectError {
    /**
     * The endpoint this socket needed is held by another socket: the requested local port (`bind`), or
     * the 4-tuple the connect would have formed (`connect`, the collision an unnamed bind against
     * a busy peer can draw). `EADDRINUSE`; the JDK's `BindException` for both.
     */
    @Value
    class AddressInUse(
        val errno: Int,
    ) : UdpConnectError

    /**
     * The requested local address is not one of this host's (`EADDRNOTAVAIL`) — the interface that
     * carried it is gone, or it never existed here. The address-level sibling of [Unreachable].
     */
    @Value
    class LocalAddressUnavailable(
        val errno: Int,
    ) : UdpConnectError

    /**
     * No path from this host to the peer: `EHOSTUNREACH`, `ENETUNREACH`, `ENETDOWN`, `EHOSTDOWN`,
     * `EAFNOSUPPORT` — the same local verdict [DatagramSendError.Unreachable] reports for a send.
     */
    @Value
    class Unreachable(
        val errno: Int,
    ) : UdpConnectError

    /**
     * The user's settings withhold [access] from this app, so no path exists until they change them:
     * Apple's Local Network privacy grant, or cellular or Wi-Fi data turned off for the app. A retry
     * cannot help; the user has to. Reported where the platform says so — Network.framework's
     * unsatisfied-path reason.
     */
    @Value
    class Denied(
        val access: DeniedAccess,
    ) : UdpConnectError

    /** Refused by policy: `EACCES`, `EPERM` (a privileged port, a sandbox, a firewall rule). */
    @Value
    class NotPermitted(
        val errno: Int,
    ) : UdpConnectError

    /**
     * The socket itself could not be created: `EMFILE`, `ENFILE`, `ENOBUFS`, `ENOMEM` — the process or
     * the host is out of descriptors or socket memory — or the platform's factory returned nothing.
     * The reason a retry loop must back off rather than try again at once.
     */
    @Value
    class SocketUnavailable(
        val errno: Int,
    ) : UdpConnectError

    /**
     * Any other POSIX failure, carrying the raw `errno` rather than a rendered message. Never
     * constructed on JVM/Android or Node, whose unrecognised failures carry no number — their raw
     * member is [Transport].
     */
    @Value
    class OsError(
        val errno: Int,
    ) : UdpConnectError

    /**
     * A failure reported in a platform's own namespace: Network.framework's `(domain, code)`, where
     * domain 1 is POSIX and the code is then the errno.
     */
    @Value
    class PlatformError(
        val domain: Int,
        val code: Int,
    ) : UdpConnectError

    /**
     * The underlying transport threw something this library does not classify, and the exception owns
     * the detail (a JVM `IOException`, a Node `Error`).
     */
    @Value
    class Transport(
        val cause: Throwable,
    ) : UdpConnectError

    /** Human-readable rendering. The structured value stays this sealed type; this is only display. */
    fun describe(): String =
        when (this) {
            is AddressInUse -> "the local endpoint or 4-tuple is already in use" + errnoSuffix(errno)
            is LocalAddressUnavailable -> "the requested local address is not available on this host" + errnoSuffix(errno)
            is Unreachable -> "no route to the peer from this host" + errnoSuffix(errno)
            is Denied -> access.describe()
            is NotPermitted -> "not permitted" + errnoSuffix(errno)
            is SocketUnavailable -> "the socket could not be created" + errnoSuffix(errno)
            is OsError -> "connect failed (errno=$errno)"
            is PlatformError -> "connect failed (domain=$domain, code=$code)"
            is Transport -> "connect failed: ${cause::class.simpleName}: ${cause.message}"
        }

    private fun errnoSuffix(errno: Int): String = if (errno == ERRNO_NOT_SURFACED) "" else " (errno=$errno)"
}

/** What a user's settings can withhold from an app, each a switch the user turns in the system's settings. */
@InternalSocketApi
enum class DeniedAccess {
    /** Reaching devices on the local network: Apple's Local Network privacy grant. */
    LocalNetwork,

    /** Cellular data for this app. */
    CellularData,

    /** Wi-Fi for this app. */
    WifiData,
    ;

    fun describe(): String =
        when (this) {
            LocalNetwork -> "this app is not allowed to reach the local network"
            CellularData -> "cellular data is turned off for this app"
            WifiData -> "Wi-Fi is turned off for this app"
        }
}

/**
 * Thrown by [UdpSocket.connect] when no connected channel could be produced; [error] says why, as a
 * value a caller can branch on. The QUIC connect ladder and its route probe catch it and map it.
 */
@InternalSocketApi
class UdpConnectException(
    val error: UdpConnectError,
    cause: Throwable? = (error as? UdpConnectError.Transport)?.cause,
) : RuntimeException(error.describe(), cause)
