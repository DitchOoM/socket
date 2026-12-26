package com.ditchoom.udp

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.Host
import com.ditchoom.address.IpFamily
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.bytes
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.InternalSocketApi

/** The classic UDP payload ceiling (65535 − 8 UDP − 20 IPv4). The default per-datagram staging size. */
val MAX_UDP_DATAGRAM_SIZE: ByteCount = 65507.bytes

/**
 * The default [BufferFactory] each channel allocates its per-datagram receive payload from when a
 * caller does not inject its own. This is the platform's proven native-capable factory — [BufferFactory.Default]
 * on the JVM/Android (a NIO-writable direct buffer), a native deterministic factory on Linux/Apple (io_uring
 * `recvmsg` / `recvfrom` and `NWConnection` all require raw native memory, which `BufferFactory.Default` is
 * *not* on Linux). Kept per-platform via `expect`/`actual` so the default never changes a platform's existing,
 * validated allocation strategy.
 */
internal expect val defaultDatagramBufferFactory: BufferFactory

/**
 * The `:udp` entry point — opens real UDP datagram channels and resolves addresses.
 *
 * This is the substrate below `Transport` (RFC §5.1): raw UDP is *addressed, unreliable, pre-framed*
 * messages, not a reliable byte stream, so it deliberately does NOT implement the reliable-stream
 * establishment SPI. What it hands back is the datagram trichotomy on real sockets, with
 * the addressing mode fixed in the return *type* — no nullable destination, no runtime mode checks.
 *
 * - [bind] opens an **addressed** channel (many peers) — an [AnyPeerDatagramChannel]: the
 *   SFU/TURN/ICE/DNS/STUN shape, where every received [com.ditchoom.udp.Datagram] carries its
 *   per-packet source, every send names its destination, and `localAddress` is plainly non-null
 *   (bind fails fast if getsockname cannot report it).
 * - [connect] opens a **connected** channel (single fixed peer) — a [OnePeerDatagramChannel]: the
 *   QUIC-datagram / `connect()`ed-UDP shape, where `send(payload)` targets the fixed peer and
 *   `localAddress` is the typed maybe-known [com.ditchoom.io.datagram.LocalAddress].
 * - [resolve] is the DNS entry point; it also installs a platform hostname resolver as [SocketAddress.resolve]'s so
 *   [SocketAddress.resolve] works process-wide (resolved-only model, RFC §10.1).
 *
 * **Owned.** [bind], [connect] and [bindMulticast] are the platform openers, an internal seam (`@InternalSocketApi`) that opens a
 * channel nobody owns. The public openers are `ConnectionScope.bindUdp`, `connectUdp` and `bindUdpMulticast` (and
 * `openDatagramLink` for a datagram link), each in three forms: the channel ends with its owner, gracefully or immediately, and
 * the owner's report says what it left. [resolve] stays here.
 *
 * Touching [UdpSocket] at all installs the platform resolver, so [SocketAddress.resolve] is live for
 * downstream code (ICE, quiche) the moment this module is on the classpath and first used.
 */
@ExperimentalDatagramApi
expect object UdpSocket {
    /**
     * Open an **addressed** UDP channel bound at [at]: [BindTo.Ephemeral] binds the wildcard address on a port the system picks. Every send names its
     * destination, and the channel's `localAddress` is plainly non-null — bind fails fast (before any
     * channel is constructed) if the platform cannot report the bound address via getsockname.
     *
     * [receiveBufferSize] bounds the staging buffer `receive()` reads into: the largest datagram that is sure to be delivered. One
     * there is no room for is dropped, as the network drops one, and never handed over cut: the receive goes on,
     * and the observer of a channel its owner opened (`bindUdp`, `connectUdp`) is told. It defaults to the UDP payload ceiling; a caller that knows
     * its datagrams are small — e.g. the QUIC datapath, whose `max_recv_udp_payload_size` is ~1452 — passes
     * a smaller value to avoid a 64 KB allocation per received packet.
     *
     * [bufferFactory] is where each received [com.ditchoom.udp.Datagram]'s payload is allocated from
     * — the allocate-and-transfer hook (RFC §4, [feedback_zero_copy_buffers]). It defaults to the platform's
     * native-capable factory; a caller with its own pool injects it here (e.g. quiche passes its `recvBufPool`,
     * a `BufferPool` — which *is* a `BufferFactory`) so the kernel lands each datagram straight in a pooled
     * buffer with no downstream copy. Ownership of the allocated payload transfers out on `receive()`; the
     * consumer frees it (a pooled factory's `freeNativeMemory()` returns it to the pool).
     */
    @InternalSocketApi
    suspend fun bind(
        at: BindTo = BindTo.Ephemeral,
        receiveBufferSize: ByteCount = MAX_UDP_DATAGRAM_SIZE,
        bufferFactory: BufferFactory = defaultDatagramBufferFactory,
    ): AnyPeerDatagramChannel

    /**
     * Open a **connected** UDP channel to [to] (resolved via [resolve]), bound at [from] ([BindTo.Ephemeral] leaves the local end to the kernel). `send(payload)` then targets the fixed peer — the connected refinement
     * has no destination parameter at all — and only datagrams from that peer are received. The
     * channel's `localAddress` is the typed maybe-known [com.ditchoom.io.datagram.LocalAddress].
     * [receiveBufferSize] and [bufferFactory] behave as in [bind].
     */
    @InternalSocketApi
    suspend fun connect(
        to: Dial.HostPort,
        from: BindTo = BindTo.Ephemeral,
        receiveBufferSize: ByteCount = MAX_UDP_DATAGRAM_SIZE,
        bufferFactory: BufferFactory = defaultDatagramBufferFactory,
    ): OnePeerDatagramChannel

    /**
     * Open a **multicast-capable** UDP channel bound to the wildcard address of [family] X     * binds the group's well-known port, or takes [LocalPort.Ephemeral] and reads the port the system chose from `localAddress`).
     * The returned [MulticastDatagramChannel] is bound and configured but **not yet joined to any group** —
     * call [MulticastDatagramChannel.joinGroup] to start receiving one. Sending to a group is an ordinary
     * `send(groupAddress, payload)`.
     *
     * `SO_REUSEADDR` (and `SO_REUSEPORT` where the platform has it) is set so several receivers on the same
     * host can bind the same multicast port — the normal multicast-listener arrangement. [family] selects
     * IPv4 (`AF_INET`, wildcard `0.0.0.0`) or IPv6 (`AF_INET6`, wildcard `::`); it must match the family of
     * every group later joined on this channel.
     *
     * [receiveBufferSize] and [bufferFactory] behave exactly as in [bind].
     */
    @InternalSocketApi
    suspend fun bindMulticast(
        port: LocalPort,
        family: IpFamily = IpFamily.V4,
        receiveBufferSize: ByteCount = MAX_UDP_DATAGRAM_SIZE,
        bufferFactory: BufferFactory = defaultDatagramBufferFactory,
    ): MulticastDatagramChannel

    /**
     * Resolve [host] on [port] to a [SocketAddress] that owns its platform representation (zero-alloc reuse
     * as a send target, RFC §4). Numeric literals resolve without a DNS lookup; hostnames perform real
     * DNS off the caller's thread, through this platform's own resolver. A name that does not resolve throws
     * [TransportException][com.ditchoom.transport.TransportException] with
     * [UnknownHost.ResolveFailed][com.ditchoom.transport.TransportFailure.UnknownHost.ResolveFailed], on every platform.
     */
    suspend fun resolve(
        host: Host,
        port: Port,
    ): SocketAddress
}
