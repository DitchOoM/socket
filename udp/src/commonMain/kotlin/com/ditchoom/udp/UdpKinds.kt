@file:OptIn(InternalSocketApi::class)

package com.ditchoom.udp

import com.ditchoom.address.BindAddress
import com.ditchoom.address.BindTo
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.UserAction
import com.ditchoom.transport.DeviceNetwork
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.deviceNetwork

internal val UdpBindError.kind: FailureKind
    get() =
        when (this) {
            is UdpBindError.AddressInUse, is UdpBindError.SocketUnavailable -> FailureKind.busy
            is UdpBindError.LocalAddressUnavailable -> FailureKind.wrongCall
            is UdpBindError.NotPermitted -> FailureKind.declined
            is UdpBindError.OsError, is UdpBindError.Transport -> FailureKind.unexpected
        }

internal val UdpConnectError.kind: FailureKind
    get() =
        when (this) {
            is UdpConnectError.AddressInUse, is UdpConnectError.SocketUnavailable -> FailureKind.busy
            is UdpConnectError.LocalAddressUnavailable -> FailureKind.wrongCall
            is UdpConnectError.Unreachable -> kindOfUnreachable(errno)
            is UdpConnectError.Denied ->
                FailureKind.needsUser(
                    when (access) {
                        DeniedAccess.LocalNetwork -> UserAction.AllowLocalNetwork
                        DeniedAccess.CellularData -> UserAction.AllowCellular
                        DeniedAccess.WifiData -> UserAction.AllowWifi
                    },
                )
            // As the same errno at a TCP connect: a firewall or a policy of this system.
            is UdpConnectError.NotPermitted -> FailureKind.needsUser(UserAction.ChangeSystemPolicy)
            is UdpConnectError.PlatformError ->
                if (domain == POSIX_DOMAIN && code in NO_NETWORK) FailureKind.offline else FailureKind.unexpected
            is UdpConnectError.OsError, is UdpConnectError.Transport -> FailureKind.unexpected
        }

/**
 * The kind of this error of a connect from [from]. Offline is what the device says of itself, as at a TCP dial: a system has the same number for
 * one address that has no way, as an IPv6 address on an IPv4 network, and Node has none. And no local address to be had is a wrong call only
 * where the call named one; else every port was taken.
 */
internal suspend fun UdpConnectError.kindFrom(
    from: BindTo,
    network: suspend () -> DeviceNetwork = ::deviceNetwork,
): FailureKind {
    val told = kind
    if (this is UdpConnectError.LocalAddressUnavailable) {
        return if (from.address is BindAddress.AnyAddress) FailureKind.busy else told
    }
    if (this !is UdpConnectError.Unreachable && told !is FailureKind.Offline) return told
    return when (network()) {
        DeviceNetwork.Some -> FailureKind.noConnection
        DeviceNetwork.None -> FailureKind.offline
        DeviceNetwork.Unsaid -> told
    }
}

/** [FailureKind.Offline] where the number says that the network is down or has no way anywhere; Node tells no number. */
private fun kindOfUnreachable(errno: Int): FailureKind = if (errno in NO_NETWORK) FailureKind.offline else FailureKind.noConnection

/** Network.framework's domain of POSIX numbers. */
private const val POSIX_DOMAIN = 1

/** `ENETDOWN` and `ENETUNREACH` of Darwin, Linux and Windows; no other system gives these numbers to an address that cannot be reached. */
private val NO_NETWORK = setOf(50, 51, 100, 101, 10050, 10051)
