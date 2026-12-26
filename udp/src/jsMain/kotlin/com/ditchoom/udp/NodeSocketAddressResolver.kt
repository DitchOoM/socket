package com.ditchoom.udp

import com.ditchoom.address.Host
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NameResolution
import com.ditchoom.transport.candidatesFor

/**
 * The Node.js resolver behind [UdpSocket.resolve]. A literal needs no lookup; a name is looked up as every connect's is
 * ([NameResolution.Platform]), and its first address taken.
 */
@OptIn(InternalSocketApi::class)
@ExperimentalDatagramApi
internal object NodeSocketAddressResolver {
    suspend fun resolve(
        host: Host,
        port: Port,
    ): SocketAddress =
        when (host) {
            is Host.Literal -> SocketAddress(host.address, port)
            is Host.Name -> SocketAddress(NameResolution.Platform.candidatesFor(host).first(), port)
        }
}
