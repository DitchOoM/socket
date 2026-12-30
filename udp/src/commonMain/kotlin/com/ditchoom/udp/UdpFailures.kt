@file:OptIn(InternalSocketApi::class, InternalIoApi::class)

package com.ditchoom.udp

import com.ditchoom.address.BindAddress
import com.ditchoom.address.BindTo
import com.ditchoom.address.Dialed
import com.ditchoom.address.LocalPort
import com.ditchoom.io.DescriptorErrno
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.ERRNO_NOT_SURFACED
import com.ditchoom.io.descriptorErrnoOf
import com.ditchoom.transport.DeviceNetwork
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.IoFault
import com.ditchoom.transport.NetworkAccess
import com.ditchoom.transport.PlatformCode
import com.ditchoom.transport.PlatformDetail
import com.ditchoom.transport.SocketOperation
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.deviceNetwork

// What an engine's refusal is in the words TCP and QUIC answer in, so that an app handles a port in use or a missing permission once.

/** This refused bind of [at]. */
internal fun UdpBindError.asFailure(at: BindTo): TransportFailure =
    when (this) {
        is UdpBindError.AddressInUse -> TransportFailure.Listen.AddressInUse(at.port, said(errno))
        is UdpBindError.LocalAddressUnavailable -> TransportFailure.Listen.AddressNotLocal(said(errno))
        is UdpBindError.NotPermitted -> TransportFailure.Listen.PermissionDenied(at.port, said(errno))
        is UdpBindError.SocketUnavailable ->
            shortOf(
                errno,
                descriptors = { TransportFailure.Resource.DescriptorsExhausted(it.exhaustion, said(errno)) },
                memory = { TransportFailure.Resource.OutOfMemory(said(errno)) },
            )
        is UdpBindError.OsError -> IoFault.Unmapped(SocketOperation.Listen, PlatformCode.Errno(errno))
        is UdpBindError.Transport -> IoFault.Unmapped(SocketOperation.Listen, codeOf(cause), PlatformDetail.Thrown(cause))
    }

/**
 * This refusal to open a socket from [from] whose one peer is [dialed]. Offline is what the device says of itself, as at a TCP dial: a system
 * has the same number for one address that has no way, as an IPv6 address on an IPv4 network, and Node has none. No local address to be
 * had, or one in use, is about [from] only where the call named it; else every port was taken.
 */
internal suspend fun UdpConnectError.asFailure(
    dialed: Dialed,
    from: BindTo,
    network: suspend () -> DeviceNetwork = ::deviceNetwork,
): TransportFailure =
    when (this) {
        is UdpConnectError.AddressInUse ->
            when (val port = from.port) {
                is LocalPort.At -> TransportFailure.Listen.AddressInUse(port, said(errno))
                LocalPort.Ephemeral -> TransportFailure.Connect.NoLocalPort(dialed, said(errno))
            }
        is UdpConnectError.LocalAddressUnavailable ->
            if (from.address is BindAddress.AnyAddress) {
                TransportFailure.Connect.NoLocalPort(dialed, said(errno))
            } else {
                TransportFailure.Listen.AddressNotLocal(said(errno))
            }
        is UdpConnectError.Unreachable -> noWay(dialed, errno, said(errno), network())
        is UdpConnectError.Denied -> TransportFailure.Connect.AccessDenied(dialed, access.asNetworkAccess())
        // As the same errno at a TCP connect: a firewall or a policy of this system.
        is UdpConnectError.NotPermitted -> TransportFailure.Connect.AccessDenied(dialed, NetworkAccess.SystemPolicy, said(errno))
        is UdpConnectError.SocketUnavailable ->
            shortOf(
                errno,
                descriptors = { TransportFailure.Connect.DescriptorsExhausted(dialed, it.exhaustion, said(errno)) },
                memory = { TransportFailure.Connect.OutOfMemory(dialed, said(errno)) },
            )
        is UdpConnectError.OsError -> IoFault.Unmapped(SocketOperation.Connect, PlatformCode.Errno(errno))
        is UdpConnectError.PlatformError -> {
            val nw = PlatformCode.Nw(domain, code)
            if (domain == POSIX_DOMAIN && code in NO_NETWORK) {
                noWay(dialed, code, PlatformDetail.Code(nw), network())
            } else {
                IoFault.Unmapped(SocketOperation.Connect, nw)
            }
        }
        is UdpConnectError.Transport -> IoFault.Unmapped(SocketOperation.Connect, codeOf(cause), PlatformDetail.Thrown(cause))
    }

/** An exception that carries the code of the platform that made it, where the platform is not the JDK. */
internal interface CarriesPlatformCode {
    val code: PlatformCode
}

private fun codeOf(cause: Throwable): PlatformCode =
    if (cause is CarriesPlatformCode) cause.code else PlatformCode.Jdk(cause::class.simpleName ?: "Throwable")

private fun said(errno: Int): PlatformDetail =
    if (errno == ERRNO_NOT_SURFACED) PlatformDetail.None else PlatformDetail.Code(PlatformCode.Errno(errno))

private fun noWay(
    dialed: Dialed,
    errno: Int,
    said: PlatformDetail,
    device: DeviceNetwork,
): TransportFailure {
    val offline =
        when (device) {
            DeviceNetwork.Some -> false
            DeviceNetwork.None -> true
            DeviceNetwork.Unsaid -> errno in NO_NETWORK
        }
    return if (offline) {
        TransportFailure.Connect.NetworkUnreachable(
            dialed,
            said,
        )
    } else {
        TransportFailure.Connect.HostUnreachable(dialed, said)
    }
}

/** What was used up when no socket was made: descriptors, memory, or what the system did not say. */
private inline fun shortOf(
    errno: Int,
    descriptors: (DescriptorErrno.Exhausted) -> TransportFailure,
    memory: () -> TransportFailure,
): TransportFailure =
    when (val table = descriptorErrnoOf(errno)) {
        is DescriptorErrno.Exhausted -> descriptors(table)
        DescriptorErrno.Other -> if (errno in NO_MEMORY) memory() else TransportFailure.Resource.NoSocket(said(errno))
    }

private fun DeniedAccess.asNetworkAccess(): NetworkAccess =
    when (this) {
        DeniedAccess.LocalNetwork -> NetworkAccess.LocalNetwork
        DeniedAccess.CellularData -> NetworkAccess.CellularData
        DeniedAccess.WifiData -> NetworkAccess.WifiData
    }

/** Network.framework's domain of POSIX numbers. */
private const val POSIX_DOMAIN = 1

/** `ENETDOWN` and `ENETUNREACH` of Darwin, Linux and Windows; no other system gives these numbers to an address that cannot be reached. */
private val NO_NETWORK = setOf(50, 51, 100, 101, 10050, 10051)

/** `ENOMEM`, and `ENOBUFS` of Darwin, Linux and Windows. */
private val NO_MEMORY = setOf(12, 55, 105, 10055)
