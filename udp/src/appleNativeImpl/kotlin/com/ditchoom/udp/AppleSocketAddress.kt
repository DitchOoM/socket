@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.udp

import com.ditchoom.address.BindTo
import com.ditchoom.address.Host
import com.ditchoom.address.InterfaceIndex
import com.ditchoom.address.IpAddress
import com.ditchoom.address.IpFamily
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.address.Zone
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.ResolveFailure
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocPointerTo
import kotlinx.cinterop.convert
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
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
import platform.posix.sockaddr_in
import platform.posix.sockaddr_in6
import platform.posix.sockaddr_storage
import platform.posix.socklen_t

/**
 * The Apple/K-N [SocketAddress] actual (RFC §4) — the Darwin twin of [com.ditchoom.socket.udp] Linux's
 * `LinuxSocketAddress`. Stores the resolved endpoint as its [ip] and [port]; the packed words of a `sockaddr` ([hi], [lo]) are read
 * off [ip], so there is no pinned native `sockaddr` to free (GC-safe, no `Cleaner`) and reuse as a send target is a zero-alloc
 * materialization into a channel-reused scratch via [writeSockaddr]. It always has a real port: a `sockaddr` with port 0 is an
 * [AppleEndpoint], never an address.
 *
 * BSD/Darwin sockaddr layout differs from Linux only in the first two bytes: `sa_len` (byte 0) +
 * single-byte `sa_family` (byte 1, `AF_INET`=2 / `AF_INET6`=30) vs Linux's uint16 `sa_family` at
 * offset 0. Port and address bytes are identical (network order at offsets 2 / 4 / 8).
 */
@ExperimentalDatagramApi
internal class AppleSocketAddress(
    override val ip: IpAddress,
    override val port: Port,
) : SocketAddress {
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

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is AppleSocketAddress) return false
        return port == other.port && ip == other.ip
    }

    override fun hashCode(): Int = 31 * ip.hashCode() + port.number

    override fun toString(): String = if (family == IpFamily.V6) "[$ip]:${port.number}" else "$ip:${port.number}"
}

/**
 * A `sockaddr` as the system holds it: an address and a port number that may be 0 (a bind or a probe the system gives the port to,
 * an `IP_PKTINFO` destination that has none). It is plumbing between the system calls and the library, never an address a caller
 * sees: [toAddress] makes the [SocketAddress] of one that has a port.
 */
@ExperimentalDatagramApi
internal class AppleEndpoint(
    val ip: IpAddress,
    val portNumber: Int,
) {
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
    private val scopeId: Int
        get() =
            when (val address = ip) {
                is IpAddress.V4 -> 0
                is IpAddress.V6 ->
                    when (val zone = address.zone) {
                        is Zone.Index -> zone.index.value.toInt()
                        Zone.None, is Zone.Named -> 0
                    }
            }

    /** The address, or null when the port is 0: no [Port] holds it. */
    fun toAddress(): AppleSocketAddress? = if (portNumber == 0) null else AppleSocketAddress(ip, Port(portNumber))

    /** What a bind to this endpoint asked: its address, on the port the system picks when [portNumber] is 0. */
    fun asBindTo(): BindTo = BindTo.at(ip, if (portNumber == 0) LocalPort.Ephemeral else LocalPort.At(Port(portNumber)))

    /** Materialize into [storage] as BSD/Darwin network-order `sockaddr` bytes; return its length. [storage] is a channel-reused scratch. */
    fun writeSockaddr(storage: sockaddr_storage): socklen_t {
        val bytes = storage.ptr.reinterpret<ByteVar>()
        for (i in 0 until sizeOf<sockaddr_storage>().toInt()) bytes[i] = 0
        return when (family) {
            IpFamily.V4 -> {
                val len = sizeOf<sockaddr_in>().toInt()
                bytes[0] = (len and 0xFF).toByte() // sin_len
                bytes[1] = (AF_INET and 0xFF).toByte() // sin_family (single byte on BSD)
                bytes[2] = ((portNumber shr 8) and 0xFF).toByte()
                bytes[3] = (portNumber and 0xFF).toByte()
                for (i in 0 until 4) bytes[4 + i] = ((lo shr (24 - 8 * i)) and 0xFF).toByte()
                len.convert()
            }
            IpFamily.V6 -> {
                val len = sizeOf<sockaddr_in6>().toInt()
                bytes[0] = (len and 0xFF).toByte() // sin6_len
                bytes[1] = (AF_INET6 and 0xFF).toByte() // sin6_family
                bytes[2] = ((portNumber shr 8) and 0xFF).toByte()
                bytes[3] = (portNumber and 0xFF).toByte()
                // offset 4..7 sin6_flowinfo = 0 (already zeroed)
                for (i in 0 until 8) bytes[8 + i] = ((hi shr (56 - 8 * i)) and 0xFF).toByte()
                for (i in 0 until 8) bytes[16 + i] = ((lo shr (56 - 8 * i)) and 0xFF).toByte()
                SockAddrWire.putHostInt(SockAddrWire.V6_SCOPE_AT, scopeId) { at, byte -> bytes[at] = byte }
                len.convert()
            }
        }
    }
}

/** The zone of a `sin6_scope_id`: the interface it indexes, or none for 0. */
private fun zoneOf(scopeId: Int): Zone = if (scopeId == 0) Zone.None else Zone.Index(InterfaceIndex(scopeId.toLong()))

private const val IPV4_MASK = 0xFFFFFFFFL

/** Materialize [this] address into [storage] as network-order `sockaddr` bytes and return its length: the send-target fast path. */
@ExperimentalDatagramApi
internal fun SocketAddress.writeSockaddr(storage: sockaddr_storage): socklen_t =
    AppleEndpoint(ip.withIndexedZone(), port.number).writeSockaddr(storage)

/** [this] as an [AppleSocketAddress]: itself when it already is one, otherwise made of its address and port. */
@ExperimentalDatagramApi
internal fun SocketAddress.asAppleAddress(): AppleSocketAddress =
    this as? AppleSocketAddress ?: AppleSocketAddress(ip.withIndexedZone(), port)

/**
 * Decode a kernel/NW-filled BSD `sockaddr` (from `recvfrom`/`getsockname`/`nw_udp_copy_*_sockaddr`) into
 * an [AppleSocketAddress], extracting the endpoint into primitives immediately so the source storage may
 * be reused. Returns `null` for a family other than IPv4/IPv6.
 */
@ExperimentalDatagramApi
internal fun sockaddrToAppleSocketAddress(addr: CPointer<sockaddr>): AppleSocketAddress? = sockaddrToAppleEndpoint(addr)?.toAddress()

/** [sockaddrToAppleSocketAddress] for a `sockaddr` that may hold port 0 (an `IP_PKTINFO` destination, a probe's `getsockname`). */
@ExperimentalDatagramApi
internal fun sockaddrToAppleEndpoint(addr: CPointer<sockaddr>): AppleEndpoint? {
    val bytes = addr.reinterpret<ByteVar>()
    val family = bytes[1].toInt() and 0xFF // sa_family is the second byte on BSD
    val port = ((bytes[2].toInt() and 0xFF) shl 8) or (bytes[3].toInt() and 0xFF)
    return when (family) {
        AF_INET -> {
            var lo = 0L
            for (i in 0 until 4) lo = (lo shl 8) or (bytes[4 + i].toLong() and 0xFF)
            AppleEndpoint(IpAddress.V4(lo.toInt()), port)
        }
        AF_INET6 -> {
            var hi = 0L
            var lo = 0L
            for (i in 0 until 8) hi = (hi shl 8) or (bytes[8 + i].toLong() and 0xFF)
            for (i in 0 until 8) lo = (lo shl 8) or (bytes[16 + i].toLong() and 0xFF)
            AppleEndpoint(IpAddress.V6(hi, lo, zoneOf(SockAddrWire.scopeId { bytes[it].toInt() })), port)
        }
        else -> null
    }
}

/**
 * Resolve [host]:[port] through `getaddrinfo` into an [AppleEndpoint]. [numericOnly] adds
 * `AI_NUMERICHOST` to skip DNS (the literal fast path). Prefers the first IPv4 result for loopback
 * determinism. Returns `null` on failure, and tells [failed] the code.
 */
@ExperimentalDatagramApi
internal fun resolveViaGetaddrinfo(
    host: String,
    port: Int,
    numericOnly: Boolean,
    failed: (code: Int) -> Unit = {},
): AppleEndpoint? =
    memScoped {
        val hints = alloc<addrinfo>()
        hints.ai_family = AF_UNSPEC
        hints.ai_socktype = SOCK_DGRAM
        if (numericOnly) hints.ai_flags = AI_NUMERICHOST
        val resultPtr = allocPointerTo<addrinfo>()
        val rc = getaddrinfo(host, port.toString(), hints.ptr, resultPtr.ptr)
        if (rc != 0) return@memScoped null.also { failed(rc) }
        try {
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
            chosen?.let { sockaddrToAppleEndpoint(it) }
        } finally {
            freeaddrinfo(resultPtr.value)
        }
    }

/**
 * The Apple hostname resolver behind [UdpSocket.resolve]. Numeric literals resolve with no lookup; hostnames perform real
 * DNS via `getaddrinfo` off the caller's dispatcher.
 */
@ExperimentalDatagramApi
internal object AppleSocketAddressResolver {
    suspend fun resolve(
        host: Host,
        port: Port,
    ): SocketAddress =
        when (host) {
            is Host.Literal -> AppleSocketAddress(host.address.withIndexedZone(), port)
            is Host.Name -> {
                var why: ResolveFailure = ResolveFailure.NotFound
                val endpoint =
                    withContext(Dispatchers.Default) {
                        resolveViaGetaddrinfo(host.lookup, port.number, numericOnly = false) { why = lookupFailureOf(it) }
                    } ?: host.notResolved(why)
                AppleSocketAddress(endpoint.ip, port)
            }
        }
}
