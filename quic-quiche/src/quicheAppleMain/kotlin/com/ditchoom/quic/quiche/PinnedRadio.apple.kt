@file:OptIn(com.ditchoom.transport.ExperimentalDatagramApi::class)

package com.ditchoom.quic.quiche

import com.ditchoom.address.Dial
import com.ditchoom.address.Dialed
import com.ditchoom.address.Host
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.bytes
import com.ditchoom.network.NetworkKind
import com.ditchoom.quic.describe
import com.ditchoom.transport.NetworkAccess
import com.ditchoom.transport.PlatformDetail
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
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
    return ConnectedUdpOpener { to, from, receiveBufferSize, bufferFactory ->
        UdpSocket.connect(to, from, receiveBufferSize.bytes, bufferFactory, requirement)
    }
}

/**
 * The typed connect failure for a primary socket NW would not open. Only [UdpConnectError] says why,
 * so it decides the [TransportFailure] leaf: no route and a user's denial are not a refusal.
 */
internal fun connectFailure(
    endpoint: SocketAddress,
    refusal: UdpConnectException,
): TransportException {
    val dialed = Dialed.Endpoint(endpoint, Dial.Endpoints(endpoint, emptyList(), Host.Literal(endpoint.ip)))
    return when (val error = refusal.error) {
        is UdpConnectError.Unreachable ->
            TransportException(
                TransportFailure.Connect.HostUnreachable(dialed, PlatformDetail.Text("$endpoint: ${error.describe()}")),
                refusal,
            )
        is UdpConnectError.Denied ->
            TransportException(
                TransportFailure.Connect.AccessDenied(
                    dialed,
                    error.access.toNetworkAccess(),
                    PlatformDetail.Text("$endpoint: ${error.describe()}"),
                ),
                refusal,
            )
        is UdpConnectError.AddressInUse, is UdpConnectError.LocalAddressUnavailable, is UdpConnectError.NotPermitted,
        is UdpConnectError.SocketUnavailable, is UdpConnectError.OsError, is UdpConnectError.PlatformError, is UdpConnectError.Transport,
        ->
            TransportException(
                TransportFailure.Connect.Refused(dialed, PlatformDetail.of(refusal.message)),
                refusal,
            )
    }
}

private fun DeniedAccess.toNetworkAccess(): NetworkAccess =
    when (this) {
        DeniedAccess.LocalNetwork -> NetworkAccess.LocalNetwork
        DeniedAccess.CellularData -> NetworkAccess.CellularData
        DeniedAccess.WifiData -> NetworkAccess.WifiData
    }
