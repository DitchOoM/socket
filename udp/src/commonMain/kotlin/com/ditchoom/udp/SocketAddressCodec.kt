/*
 * The type-safe sockaddr SPI for the QUIC cutover (RFC §4). A resolved SocketAddress is passed
 * around as the currency; only at a native-engine FFI wall (quiche's recv_info.from / send_info.to)
 * is it materialized into C-sockaddr bytes, via this buffer-codec Codec. One tested codec shared by
 * every backend, so no engine carries its own byte-poking. Reusable by ../webrtc (ICE/DTLS also hand
 * sockaddrs to a native engine).
 */
package com.ditchoom.udp

import com.ditchoom.io.datagram.ReceivedDatagram
import com.ditchoom.address.IpAddress
import com.ditchoom.address.IpFamily
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.Codec
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.transport.ExperimentalDatagramApi

private const val IPV4_MASK = 0xFFFFFFFFL

/** `sizeof(sockaddr_in)` — IPv4 wire length. */
internal const val SOCKADDR_IN_SIZE: Int = SockAddrWire.V4_SIZE

/** `sizeof(sockaddr_in6)` — IPv6 wire length. */
internal const val SOCKADDR_IN6_SIZE: Int = SockAddrWire.V6_SIZE

/** How a `sockaddr` starts: BSD/Darwin prefix a one-byte length then a one-byte family; Linux and Windows have a host-order `u16` family. */
@InternalDatagramLoopApi
enum class SockAddrHeader {
    /** `[len][family]`. */
    LengthByte,

    /** A host-order `u16` family, no length byte. */
    FamilyU16,
}

/**
 * The platform-specific bits of the C `sockaddr` layout, supplied per target so [SocketAddressCodec]
 * itself stays pure-common.
 *
 * @property header BSD/Darwin prefix the struct with a 1-byte length then a 1-byte `sa_family`
 *   (`sin_len`/`sin6_len`); Linux/Windows use a 2-byte `sa_family` (host byte order) with no length
 *   byte.
 * @property afInet the OS `AF_INET` constant (2 everywhere).
 * @property afInet6 the OS `AF_INET6` constant — **platform-critical**: Linux 10, BSD/Darwin 30,
 *   Windows 23. quiche compares `sa_family` against the value baked into the target it was compiled
 *   for; a mismatch makes it reject the sockaddr ("unsupported address type", ffi.rs) — a hard panic.
 */

@InternalDatagramLoopApi
data class SockAddrLayout(
    val header: SockAddrHeader,
    val afInet: Int,
    val afInet6: Int,
)

/**
 * Encodes/decodes a [SocketAddress] as native C `sockaddr` bytes for handoff to a native transport
 * engine's FFI (quiche `recv_info`/`send_info`). Construct with the running target's [SockAddrLayout]
 * (from `linuxSockAddrLayout` / `appleSockAddrLayout` / `hostOsSockAddrLayout()`), write into a
 * **native** buffer (`BufferFactory.deterministic()`), and hand the engine `nativeAddress` +
 * [wireSize]; quiche's `recv_info` copies the bytes inline, so the buffer need only outlive the call.
 *
 * Byte layout (network order for port/address, matching the proven quiche originals):
 * IPv4 (16 B): family-field(2) · port(2) · addr(4) · zero(8).
 * IPv6 (28 B): family-field(2) · port(2) · flowinfo(4=0) · addr(16) · scope_id(4=0).
 * The family-field is `[len][family]` on BSD, `[family_lo][family_hi]` (host order) elsewhere.
 *
 * [encode] takes any [SocketAddress]: it reads [SocketAddress.ip] and [SocketAddress.port]. Scope ids are not written (always 0).
 */
@ExperimentalDatagramApi
class SocketAddressCodec(
    private val layout: SockAddrLayout,
) : Codec<SocketAddress> {
    override val wireSize: WireSize = WireSize.between(SOCKADDR_IN_SIZE.bytes, SOCKADDR_IN6_SIZE.bytes)

    override fun wireSize(
        value: SocketAddress,
        context: EncodeContext,
    ): WireSize = WireSize.exact((if (value.ip.family == IpFamily.V6) SOCKADDR_IN6_SIZE else SOCKADDR_IN_SIZE).bytes)

    override fun encode(
        buffer: WriteBuffer,
        value: SocketAddress,
        context: EncodeContext,
    ) {
        when (val ip = value.ip) {
            is IpAddress.V4 -> SockAddrWire.write(buffer, layout, IpFamily.V4, value.port.number, 0L, ip.bits.toLong() and IPV4_MASK)
            is IpAddress.V6 -> SockAddrWire.write(buffer, layout, IpFamily.V6, value.port.number, ip.hi, ip.lo)
        }
    }

    /**
     * Decode C `sockaddr` bytes into a [SocketAddress]. Provided for symmetry, testing, and generic
     * codec use; the QUIC datapath does not use it (received sources arrive already decoded as
     * `ReceivedDatagram.peer`, and quiche's own `send_info` decode stays internal to the driver). Produces a
     * common [SocketAddress] of the address in the bytes; a port of 0 is no [Port] and throws [com.ditchoom.address.PortOutOfRange].
     */
    override fun decode(
        buffer: ReadBuffer,
        context: DecodeContext,
    ): SocketAddress {
        val start = buffer.position()
        val port = Port(SockAddrWire.port { buffer[start + it].toInt() })
        return if (SockAddrWire.familyOf(layout) { buffer[start + it].toInt() } == 6) {
            val hi = SockAddrWire.v6Hi { buffer[start + it].toInt() }
            val lo = SockAddrWire.v6Lo { buffer[start + it].toInt() }
            buffer.position(start + SOCKADDR_IN6_SIZE)
            SocketAddress(IpAddress.V6(hi, lo), port)
        } else {
            val v4 = SockAddrWire.v4 { buffer[start + it].toInt() }
            buffer.position(start + SOCKADDR_IN_SIZE)
            SocketAddress(IpAddress.V4(v4.toInt()), port)
        }
    }
}
