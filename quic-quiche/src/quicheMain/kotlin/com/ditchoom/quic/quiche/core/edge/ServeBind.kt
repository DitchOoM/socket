package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.BindAddress
import com.ditchoom.address.BindTo
import com.ditchoom.address.Host
import com.ditchoom.address.Port
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.QuicCloseCircumstance
import com.ditchoom.quic.quiche.NativeSocketRefusal
import com.ditchoom.quic.quiche.SocketRefusal
import com.ditchoom.quic.quiche.hasNamedZone
import com.ditchoom.quic.quiche.toPeerKey
import com.ditchoom.udp.UdpSocket

/** The resolver takes an address with a port; the bind's own is added after. */
private val ANY_PORT = Port(1)

/**
 * The key a server binds for [at], a zone given by name as its interface's index. A zone no interface has is an address this host does not
 * hold, and fails as one: without its zone it would be another address.
 */
internal suspend fun serveBindOf(at: BindTo): PeerKey {
    val wanted = at.address
    if (wanted !is BindAddress.At || !wanted.address.hasNamedZone()) return at.toPeerKey()
    val address = UdpSocket.resolve(Host.Literal(wanted.address), ANY_PORT).getOrElse { notHeld() }.ip
    if (address.hasNamedZone()) notHeld()
    return BindTo.at(address, at.port).toPeerKey()
}

private fun notHeld(): Nothing =
    raise(Raised.SocketRefused(NativeSocketRefusal(SocketRefusal.EAddrNotAvail)), QuicCloseCircumstance.HandshakeFailed)
