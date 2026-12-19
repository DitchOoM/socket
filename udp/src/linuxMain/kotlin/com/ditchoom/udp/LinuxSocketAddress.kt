@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.udp

import com.ditchoom.address.InterfaceIndex
import com.ditchoom.address.IpAddress
import com.ditchoom.address.IpFamily
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.address.Zone
import com.ditchoom.transport.ExperimentalDatagramApi
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocPointerTo
import kotlinx.cinterop.convert
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.plus
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.set
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.value
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import platform.posix.AF_INET
import platform.posix.AF_INET6
import platform.posix.AF_UNSPEC
import platform.posix.AI_NUMERICHOST
import platform.posix.SOCK_DGRAM
import platform.posix.addrinfo
import platform.posix.freeaddrinfo
import platform.posix.getaddrinfo
import platform.posix.sockaddr
import platform.posix.sockaddr_storage
import platform.posix.socklen_t

/**
 * The Linux/K-N [SocketAddress] actual (RFC §4). Holds the resolved endpoint as its [ip] and port; the packed words of a
 * `sockaddr` ([hi], [lo], [scopeId]) are read off [ip] without allocating. No pinned native `sockaddr` is held, so there is
 * nothing to free (GC-safe, no `Cleaner`): reuse as a send target is a zero-alloc materialization of those words into a
 * channel's reused scratch `sockaddr` via [writeSockaddr]. That is what deletes the quiche `PathKey -> sockaddr` 1-entry
 * `lastDest` cache.
 *
 * `sin6_scope_id` is the zone of an IPv6 [ip]: the index of the interface the address is scoped to, or 0 for none.
 * It is not decoration. `fe80::/10` is only an address *on an interface*: the same bits can name a different host on every
 * link a machine is attached to, and the kernel refuses to use one as a source, or even to bind it, without knowing which
 * (`EINVAL` from both `ip6_datagram_send_ctl` and `inet6_bind`, measured). So a link-local address that lost its scope on
 * the way through this library is not a slightly-degraded address, it is an unusable one, and the whole reply path for a
 * server whose only addresses are link-local depends on it surviving. Always 0 for IPv4. A zone by name has no index here
 * and reads as 0 until a dial turns it into one.
 */
@ExperimentalDatagramApi
internal class LinuxSocketAddress(
    override val ip: IpAddress,
    /**
     * The port as a sockaddr holds it: 0 for the ephemeral port of a bind request, which is no [Port]. Only the bind path makes
     * an address with port 0 and never hands it out; reading [port] on one throws [com.ditchoom.address.PortOutOfRange].
     */
    override val portNumber: Int,
) : SocketAddress,
    PortNumbered {
    override val port: Port get() = Port(portNumber)

    /** The family, read off [ip]. */
    val family: IpFamily get() = ip.family

    /** The first eight bytes of an IPv6 address, as a big-endian number; 0 for IPv4. */
    val hi: Long
        get() =
            when (val address = ip) {
                is IpAddress.V4 -> 0L
                is IpAddress.V6 -> address.hi
            }

    /** The last eight bytes of an IPv6 address, or the 32 bits of an IPv4 one, as a big-endian number. */
    val lo: Long
        get() =
            when (val address = ip) {
                is IpAddress.V4 -> address.bits.toLong() and IPV4_MASK
                is IpAddress.V6 -> address.lo
            }

    /** `sin6_scope_id`: the interface index of a scoped IPv6 address, 0 for none. */
    val scopeId: Int
        get() =
            when (val address = ip) {
                is IpAddress.V4 -> 0
                is IpAddress.V6 ->
                    when (val zone = address.zone) {
                        is Zone.Index -> zone.index.value.toInt()
                        Zone.None, is Zone.Named -> 0
                    }
            }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is LinuxSocketAddress) return false
        return portNumber == other.portNumber && ip == other.ip
    }

    override fun hashCode(): Int = 31 * ip.hashCode() + portNumber

    // The zone is part of the address (RFC 4007): two link-locals that differ only by interface are different endpoints, and
    // IpAddress prints it, so a rendering never shows two unequal addresses identically.
    override fun toString(): String = if (family == IpFamily.V6) "[$ip]:$portNumber" else "$ip:$portNumber"
}

private const val IPV4_MASK = 0xFFFFFFFFL

/**
 * The Linux C `sockaddr` layout for [SocketAddressCodec]: no length byte, 2-byte host-order
 * `sa_family`, `AF_INET6` = 10.
 */
@ExperimentalDatagramApi
@InternalDatagramLoopApi
val linuxSockAddrLayout: SockAddrLayout = SockAddrLayout(hasLenByte = false, afInet = AF_INET, afInet6 = AF_INET6)

/**
 * Materialize [this] address into [storage] as network-order `sockaddr` bytes and return its length —
 * the send-target fast path (zero-alloc; [storage] is a channel-reused scratch buffer). Byte layout
 * matches the proven quiche `PathKey.toSockAddrBuffer` encoding: family in host order (Linux is LE),
 * port and address in network order. A foreign [SocketAddress] (a common literal reaching a real
 * socket) is re-parsed from its numeric [SocketAddress.host].
 */
@ExperimentalDatagramApi
internal fun SocketAddress.writeSockaddr(storage: sockaddr_storage): socklen_t {
    val linux = asLinuxAddress()
    val bytes = storage.ptr.reinterpret<ByteVar>()
    // zero the whole storage so the bytes past the sockaddr are 0
    for (i in 0 until sizeOf<sockaddr_storage>().toInt()) bytes[i] = 0
    val v6 = linux.family == IpFamily.V6
    val size =
        SockAddrWire.write(linuxSockAddrLayout, v6, linux.portNumber, linux.hi, linux.lo, linux.scopeId) { at, byte ->
            bytes[at] =
                byte
        }
    return size.convert()
}

/**
 * [this] as a [LinuxSocketAddress]: itself when it already is one, and otherwise made of its [SocketAddress.ip] and
 * [SocketAddress.port] (a common address that reached a real socket).
 *
 * Lifted out of [writeSockaddr] because the send-side source pin needs the same normalization without
 * materializing a sockaddr at all: it reads the packed address bits straight into an `IP_PKTINFO`
 * control message. Two normalizations that could disagree about the same address — one deciding a
 * literal is IPv4 and the other IPv6, say — would put the destination and the source of one datagram
 * in different families, which is exactly the bug the source pin exists to prevent.
 *
 * A [SocketAddress] in this library is a *resolved* endpoint, so there is no name to refuse here.
 */
@ExperimentalDatagramApi
internal fun SocketAddress.asLinuxAddress(): LinuxSocketAddress = this as? LinuxSocketAddress ?: LinuxSocketAddress(ip, port.number)

/**
 * Decode a kernel-filled `sockaddr` (from `recvmsg`/`getsockname`) into a [LinuxSocketAddress],
 * extracting the endpoint into primitives immediately so the caller may reuse the source storage. Returns `null`
 * for a family other than IPv4/IPv6.
 */
@ExperimentalDatagramApi
internal fun sockaddrToLinuxSocketAddress(addr: CPointer<sockaddr>): LinuxSocketAddress? {
    val bytes = addr.reinterpret<ByteVar>()
    // Lambda literals at each call, so the inline readers cost no object per datagram.
    val port = SockAddrWire.port { bytes[it].toInt() }
    return when (SockAddrWire.familyOf(linuxSockAddrLayout) { bytes[it].toInt() }) {
        4 -> LinuxSocketAddress(IpAddress.V4(SockAddrWire.v4 { bytes[it].toInt() }.toInt()), port)
        6 ->
            // sin6_scope_id is filled by the kernel for a link-local peer and by getaddrinfo for a `fe80::1%eth0`
            // literal; every caller passes a storage of at least 28 bytes, so it is in bounds whenever the family says IPv6.
            LinuxSocketAddress(
                IpAddress.V6(
                    SockAddrWire.v6Hi { bytes[it].toInt() },
                    SockAddrWire.v6Lo { bytes[it].toInt() },
                    zoneOf(SockAddrWire.scopeId { bytes[it].toInt() }),
                ),
                port,
            )
        else -> null
    }
}

/** The zone of a `sin6_scope_id`: the interface it indexes, or none for 0. */
private fun zoneOf(scopeId: Int): Zone = if (scopeId == 0) Zone.None else Zone.Index(InterfaceIndex(scopeId.toLong()))

/**
 * Resolve [host]:[port] through `getaddrinfo` into a [LinuxSocketAddress]. When [numericOnly] is set,
 * `AI_NUMERICHOST` skips any DNS lookup (the literal fast path). Returns `null` if resolution fails.
 * Prefers the first IPv4 result, else the first IPv6, for loopback determinism.
 */
@ExperimentalDatagramApi
internal fun resolveViaGetaddrinfo(
    host: String,
    port: Int,
    numericOnly: Boolean,
): LinuxSocketAddress? =
    memScoped {
        val hints = alloc<addrinfo>()
        hints.ai_family = AF_UNSPEC
        hints.ai_socktype = SOCK_DGRAM
        if (numericOnly) hints.ai_flags = AI_NUMERICHOST
        val resultPtr = allocPointerTo<addrinfo>()
        val rc = getaddrinfo(host, port.toString(), hints.ptr, resultPtr.ptr)
        if (rc != 0) return@memScoped null
        try {
            // Walk the list: prefer an IPv4 answer for deterministic loopback behavior, else first.
            var chosen: CPointer<sockaddr>? = null
            var node: CPointer<addrinfo>? = resultPtr.value
            while (node != null) {
                val ai = node.pointed
                val sa = ai.ai_addr
                if (sa != null) {
                    if (chosen == null) chosen = sa
                    if (ai.ai_family == AF_INET) {
                        chosen = sa
                        break
                    }
                }
                node = ai.ai_next
            }
            chosen?.let { sockaddrToLinuxSocketAddress(it) }
        } finally {
            freeaddrinfo(resultPtr.value)
        }
    }

/**
 * The Linux hostname resolver behind [UdpSocket.resolve]. Numeric literals resolve with no lookup; hostnames perform real
 * DNS via `getaddrinfo`, off the caller's dispatcher. The result is a [LinuxSocketAddress] owning its resolved address for
 * zero-alloc reuse as a send target.
 */
@ExperimentalDatagramApi
internal object LinuxSocketAddressResolver {
    suspend fun resolve(
        host: String,
        port: Int,
    ): SocketAddress {
        require(port in 0..65535) { "port out of range: $port" }
        // AI_NUMERICHOST never asks DNS: a literal resolves here, with no hop to another dispatcher.
        resolveViaGetaddrinfo(host, port, numericOnly = true)?.let { return it }
        return withContext(Dispatchers.Default) {
            resolveViaGetaddrinfo(host, port, numericOnly = false)
                ?: throw IllegalArgumentException("Could not resolve host: '$host'")
        }
    }
}
