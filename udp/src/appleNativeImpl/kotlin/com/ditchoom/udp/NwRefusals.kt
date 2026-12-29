package com.ditchoom.udp

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.ERRNO_NOT_SURFACED
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.PlatformDomain
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.get
import platform.posix.AF_INET
import platform.posix.AF_INET6

private const val DOMAIN_NONE = 0
private const val DOMAIN_POSIX = 1
private const val DOMAIN_DNS = 2
private const val DOMAIN_TLS = 3

/** What a Network.framework error of [domain] and [code] said, in the link vocabulary: domain 1 is POSIX, and a connection that ended with no error was cancelled. */
@OptIn(InternalIoApi::class)
internal fun nwRefusal(
    domain: Int,
    code: Int,
): DatagramRefusal =
    when (domain) {
        DOMAIN_NONE -> DatagramRefusal.LinkRefusal.Closed
        DOMAIN_POSIX -> posixRefusal(code)
        DOMAIN_DNS -> DatagramRefusal.LinkRefusal.Broken.Platform(PlatformDomain.Dns, code)
        DOMAIN_TLS -> DatagramRefusal.LinkRefusal.Broken.Platform(PlatformDomain.Tls, code)
        else -> DatagramRefusal.LinkRefusal.Broken.Platform(PlatformDomain.NetworkFramework, code)
    }

/** What a connect that could not settle said, in the link vocabulary. */
@OptIn(InternalIoApi::class)
internal fun refusalOfConnect(error: UdpConnectError): DatagramRefusal =
    when (error) {
        is UdpConnectError.Denied -> DatagramRefusal.PeerRefusal.NotPermitted
        is UdpConnectError.NotPermitted -> DatagramRefusal.PeerRefusal.NotPermitted
        is UdpConnectError.Unreachable ->
            if (error.errno ==
                ERRNO_NOT_SURFACED
            ) {
                DatagramRefusal.LinkRefusal.NetworkGone
            } else {
                posixRefusal(error.errno)
            }
        is UdpConnectError.AddressInUse -> DatagramRefusal.Address.InUse
        is UdpConnectError.LocalAddressUnavailable -> DatagramRefusal.Address.Unavailable
        is UdpConnectError.SocketUnavailable -> posixRefusal(error.errno)
        is UdpConnectError.OsError -> posixRefusal(error.errno)
        is UdpConnectError.PlatformError -> nwRefusal(error.domain, error.code)
        is UdpConnectError.Transport -> DatagramRefusal.LinkRefusal.Broken.Unnamed
    }

/** The key of the BSD `sockaddr` at [bytes] (length, family, port, then the address): [PeerKey.Unknown] for a family this library does not carry. */
@OptIn(ExperimentalForeignApi::class, InternalIoApi::class)
internal fun peerKeyOfSockaddr(bytes: CPointer<ByteVar>): PeerKey {
    val port = ((bytes[2].toInt() and 0xFF) shl 8) or (bytes[3].toInt() and 0xFF)
    return when (bytes[1].toInt() and 0xFF) {
        AF_INET -> {
            var address = 0L
            for (i in 0 until 4) address = (address shl 8) or (bytes[4 + i].toLong() and 0xFF)
            PeerKey.v4(port, address)
        }
        AF_INET6 -> {
            var hi = 0L
            var lo = 0L
            for (i in 0 until 8) hi = (hi shl 8) or (bytes[8 + i].toLong() and 0xFF)
            for (i in 0 until 8) lo = (lo shl 8) or (bytes[16 + i].toLong() and 0xFF)
            PeerKey.v6(port, hi, lo, SockAddrWire.scopeId { bytes[it].toInt() })
        }
        else -> PeerKey.Unknown
    }
}

/** The code of [readyWithoutAddress]: no Network.framework error has it (its own are positive). */
internal const val NW_CODE_READY_WITHOUT_ADDRESS = -1

/** A connection that was ready but whose path named no local address by the open's bound. The vocabulary has no leaf of its own for it, so it is a refusal of Network.framework's domain with [NW_CODE_READY_WITHOUT_ADDRESS]. */
@OptIn(InternalIoApi::class)
internal fun readyWithoutAddress(): DatagramRefusal =
    DatagramRefusal.LinkRefusal.Broken.Platform(PlatformDomain.NetworkFramework, NW_CODE_READY_WITHOUT_ADDRESS)
