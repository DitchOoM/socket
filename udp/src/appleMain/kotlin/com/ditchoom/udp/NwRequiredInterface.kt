package com.ditchoom.udp

import com.ditchoom.address.AroundVpn
import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.datagram.OnePeerDatagramChannel

// In `appleMain`, not `appleNativeImpl`, so `:quic`'s own `quicheAppleMain` resolves it
// from metadata — see AppleUdpShared.kt. No platform-width types here.

/**
 * The kind of interface an Apple [UdpSocket.connect] is confined to — Network.framework's
 * `nw_parameters_set_required_interface_type`.
 */
@InternalSocketApi
enum class NwRequiredInterface(
    /** The `nw_interface_type_t` value. */
    internal val nwInterfaceType: Int,
) {
    Wifi(nwInterfaceType = 1),
    Cellular(nwInterfaceType = 2),
    Wired(nwInterfaceType = 3),
}

/**
 * [UdpSocket.connect], confined to an interface of [requiredInterface]'s kind whatever the default
 * route is. With no such interface up, or none that reaches [to], NW reports the path
 * unsatisfied and the connect fails at once with [UdpConnectError.Unreachable]. [from] is
 * advisory, as for every Apple connect.
 *
 * Such a connection goes around a VPN if the device has one, and nothing here knows whether it has: so the caller says [AroundVpn.Allowed], or takes
 * the [UdpSocket.connect] without an interface. A QUIC connection is told (`withNetworks`).
 */
@InternalSocketApi
@ExperimentalDatagramApi
expect suspend fun UdpSocket.connect(
    to: Dial.HostPort,
    from: BindTo,
    receiveBufferSize: ByteCount,
    bufferFactory: BufferFactory,
    requiredInterface: NwRequiredInterface,
    around: AroundVpn.Allowed,
): OnePeerDatagramChannel
