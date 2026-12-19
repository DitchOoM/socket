@file:OptIn(com.ditchoom.transport.ExperimentalDatagramApi::class)

package com.ditchoom.quic.quiche

import com.ditchoom.buffer.bytes
import com.ditchoom.network.NetworkKind
import com.ditchoom.quic.QuicCandidate
import com.ditchoom.quic.describe
import com.ditchoom.transport.ConnectionFailureReason
import com.ditchoom.transport.NetworkAccess
import com.ditchoom.transport.SocketConnectionException
import com.ditchoom.udp.DeniedAccess
import com.ditchoom.udp.NwRequiredInterface
import com.ditchoom.udp.UdpConnectError
import com.ditchoom.udp.UdpConnectException
import com.ditchoom.udp.UdpSocket
import com.ditchoom.udp.connect

/** The interface type an `NWConnection` pinned to this radio requires. */
internal val NetworkKind.Radio.nwRequirement: NwRequiredInterface
    get() =
        when (this) {
            NetworkKind.Wifi -> NwRequiredInterface.Wifi
            NetworkKind.Cellular -> NwRequiredInterface.Cellular
        }

/** Opens every socket confined to [radio]'s interface type, whatever the default route is. */
internal fun pinnedTo(radio: NetworkKind.Radio): ConnectedUdpOpener {
    val requirement = radio.nwRequirement
    return ConnectedUdpOpener { remoteHost, remotePort, localHost, localPort, receiveBufferSize, bufferFactory ->
        UdpSocket.connect(remoteHost, remotePort, localHost, localPort, receiveBufferSize.bytes, bufferFactory, requirement)
    }
}

/**
 * The typed connect failure for a primary socket NW would not open. Only [UdpConnectError] says why,
 * so it decides the [ConnectionFailureReason]: no route and a user's denial are not a refusal.
 */
internal fun connectFailure(
    endpoint: QuicCandidate,
    refusal: UdpConnectException,
): SocketConnectionException =
    when (val error = refusal.error) {
        is UdpConnectError.Unreachable ->
            SocketConnectionException.HostUnreachable("${endpoint.address}:${endpoint.port}: ${error.describe()}", refusal)
        is UdpConnectError.Denied ->
            SocketConnectionException.Other(
                ConnectionFailureReason.AccessDenied(error.access.toNetworkAccess()),
                "${endpoint.address}:${endpoint.port}: ${error.describe()}",
                refusal,
            )
        is UdpConnectError.AddressInUse, is UdpConnectError.LocalAddressUnavailable, is UdpConnectError.NotPermitted,
        is UdpConnectError.SocketUnavailable, is UdpConnectError.OsError, is UdpConnectError.PlatformError, is UdpConnectError.Transport,
        -> SocketConnectionException.Refused(endpoint.address.toString(), endpoint.port, refusal, platformError = refusal.message)
    }

private fun DeniedAccess.toNetworkAccess(): NetworkAccess =
    when (this) {
        DeniedAccess.LocalNetwork -> NetworkAccess.LocalNetwork
        DeniedAccess.CellularData -> NetworkAccess.CellularData
        DeniedAccess.WifiData -> NetworkAccess.WifiData
    }
