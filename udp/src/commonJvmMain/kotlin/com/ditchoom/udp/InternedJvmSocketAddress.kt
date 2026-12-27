package com.ditchoom.udp

import com.ditchoom.address.InterfaceIndex
import com.ditchoom.address.InternalAddressApi
import com.ditchoom.address.IpAddress
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.address.Zone
import com.ditchoom.transport.ExperimentalDatagramApi
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress

/**
 * A JVM/Android [SocketAddress] that **owns** an interned [InetSocketAddress] (RFC §4).
 *
 * Constructed once, out of band (via [UdpSocket.resolve] or recovered from a received packet's source),
 * so reuse as a send target is a field read off [inet] — never a resolve-and-pin. That is exactly what
 * makes fan-out to many distinct peers zero-alloc and lets the JVM datagram channel DROP the 1-entry
 * `lastDest` cache the quiche `NioUdpChannel` had to carry. Proven zero-alloc for 1000 distinct
 * destinations by `SocketAddressAllocationTest`.
 */
@OptIn(InternalAddressApi::class)
@ExperimentalDatagramApi
internal class InternedJvmSocketAddress(
    val inet: InetSocketAddress,
) : SocketAddress() {
    /** Made with the wrapper, so once per source and never per packet: it is what a claim or a map compares. */
    override val ip: IpAddress = ipOf(inet.address ?: error("InternedJvmSocketAddress requires a resolved address"))
    override val port: Port get() = Port(inet.port)

    /** Whether this is [sender] already. The JDK compares two addresses without their scope, which names the link of a link-local one. */
    fun isOf(sender: InetSocketAddress): Boolean = inet === sender || (inet == sender && scopeOf(inet.address) == scopeOf(sender.address))
}

/** The address of [address], read from its bytes: a platform boundary, so the one copy of them is allowed. */
private fun ipOf(address: InetAddress): IpAddress {
    @Suppress("NoByteArrayInProd") // java.net.InetAddress.getAddress() boundary
    val b = address.address
    if (address !is Inet6Address) return IpAddress.V4(bigEndian(b, 0, 4).toInt())
    val scope = scopeOf(address)
    val zone = if (scope > 0) Zone.Index(InterfaceIndex(scope.toLong())) else Zone.None
    return IpAddress.V6(bigEndian(b, 0, 8), bigEndian(b, 8, 8), zone)
}

/** Pack [n] big-endian bytes of [b] starting at [offset] into a long. */
private fun bigEndian(
    b: ByteArray,
    offset: Int,
    n: Int,
): Long {
    var v = 0L
    for (i in 0 until n) v = (v shl 8) or (b[offset + i].toLong() and 0xFF)
    return v
}

/**
 * The running host-OS C `sockaddr` layout for [SocketAddressCodec] on JVM/Android. Unlike the K/N
 * targets (which know their OS at compile time), a JVM jar runs on Linux, macOS, or Windows, so the
 * `AF_INET6` value and the BSD length-byte convention are detected at runtime from `os.name`. This
 * mirrors the exact detection the quiche `SockAddrUtil` used — a wrong `AF_INET6` (Linux 10 / BSD 30 /
 * Windows 23) makes quiche reject the sockaddr with a hard panic.
 */
@ExperimentalDatagramApi
@InternalDatagramLoopApi
fun hostOsSockAddrLayout(): SockAddrLayout {
    val osName = System.getProperty("os.name").lowercase()
    val isBsd = osName.contains("mac") || osName.contains("darwin") || osName.contains("bsd")
    val isWindows = osName.contains("win")
    val afInet6 =
        when {
            isBsd -> 30
            isWindows -> 23
            else -> 10
        }
    return SockAddrLayout(header = if (isBsd) SockAddrHeader.LengthByte else SockAddrHeader.FamilyU16, afInet = 2, afInet6 = afInet6)
}

/**
 * The JVM send-target SPI: extract an [InetSocketAddress] from any [SocketAddress].
 *
 * Fast path — an [InternedJvmSocketAddress] yields its owned [InternedJvmSocketAddress.inet] with a
 * field read (the zero-alloc many-dest path). Otherwise (a literal, or another module's, reaching a real
 * socket) derive one from the resolved [SocketAddress.ip]:[SocketAddress.port]. A resolved address
 * always carries a numeric host, so [InetAddress.getByName] is a literal parse, not a DNS lookup.
 */
@ExperimentalDatagramApi
internal fun SocketAddress.toInetSocketAddress(): InetSocketAddress =
    when (this) {
        is InternedJvmSocketAddress -> inet
        else -> InetSocketAddress(InetAddress.getByName(ip.toString()), port.number)
    }
