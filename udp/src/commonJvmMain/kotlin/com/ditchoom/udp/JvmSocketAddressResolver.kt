package com.ditchoom.udp

import com.ditchoom.address.Host
import com.ditchoom.address.IpAddress
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NameResolution
import com.ditchoom.transport.candidatesFor
import java.net.InetAddress
import java.net.InetSocketAddress

/**
 * The JVM/Android resolver behind [UdpSocket.resolve]. A literal is parsed on the caller's thread, with no lookup and no dispatcher hop; a
 * name is looked up as every connect's is ([NameResolution.Platform]), and its first address taken. Either way the result is an
 * [InternedJvmSocketAddress] that owns its [InetSocketAddress] for zero-alloc reuse as a send target.
 */
@OptIn(InternalSocketApi::class)
@ExperimentalDatagramApi
internal object JvmSocketAddressResolver {
    suspend fun resolve(
        host: Host,
        port: Port,
    ): SocketAddress =
        when (host) {
            is Host.Literal -> interned(host.address, port)
            is Host.Name -> interned(NameResolution.Platform.candidatesFor(host).first(), port)
        }

    private fun interned(
        ip: IpAddress,
        port: Port,
    ): SocketAddress {
        val address = ip.withIndexedZone()
        // A zone no interface has: the JDK makes no address of it, and the zone is still there for whoever reads the answer.
        return if (address.hasNamedZone()) {
            SocketAddress(address, port)
        } else {
            InternedJvmSocketAddress(InetSocketAddress(InetAddress.getByName(address.toString()), port.number))
        }
    }
}
